package com.agent.codereviewagent.service;

import com.agent.codereviewagent.config.GitlabProperties;
import com.agent.codereviewagent.config.GithubProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;

/** 用户输入只用于定位仓库；所有携带 token 的请求仍发往管理员配置的平台 API。 */
@Service
public class RepositoryAccess {
    private static final String UNTRUSTED_PROTOCOL_MESSAGE =
            "仓库链接必须是受信任平台的仓库地址（GitHub 仅支持 HTTPS；GitLab 仅在服务端配置为 HTTP 时允许同源 HTTP）";

    private final RepositoryClient github;
    private final GitlabClient gitlab;
    private final GithubProperties githubSettings;
    private final GitlabProperties gitlabSettings;

    public RepositoryAccess(@Qualifier("githubClient") RepositoryClient github, GitlabClient gitlab,
                            GithubProperties githubSettings, GitlabProperties gitlabSettings) {
        this.github = github; this.gitlab = gitlab; this.githubSettings = githubSettings; this.gitlabSettings = gitlabSettings;
    }

    public record Address(String platform, String fullName, String url) {}
    public Address address(String url) {
        URI uri;
        try { uri = URI.create(url == null ? "" : url.trim()); }
        catch (IllegalArgumentException ignored) { throw new IllegalArgumentException("无效的仓库链接"); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!"https".equals(scheme) && !"http".equals(scheme))
                || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getRawPath() == null || uri.getRawPath().contains("%")) {
            throw new IllegalArgumentException(UNTRUSTED_PROTOCOL_MESSAGE);
        }
        URI gh = configuredBase(githubSettings.getBaseUrl());
        URI gl = configuredBase(gitlabSettings.getBaseUrl());
        if ("http".equals(scheme)) {
            // GitHub 仅接受 HTTPS；GitLab 仅在服务端 base-url 配置为 HTTP 时放行同主机同端口的 HTTP 仓库地址。
            boolean gitlabAllowsHttp = gl != null && "http".equalsIgnoreCase(gl.getScheme())
                    && uri.getHost().equalsIgnoreCase(gl.getHost()) && port(uri) == port(gl);
            if (!gitlabAllowsHttp) {
                throw new IllegalArgumentException(UNTRUSTED_PROTOCOL_MESSAGE);
            }
        }
        String ghHost = gh == null ? null : ("api.github.com".equalsIgnoreCase(gh.getHost()) ? "github.com" : gh.getHost());
        boolean isGithub = gh != null && uri.getHost().equalsIgnoreCase(ghHost) && port(uri) == port(gh);
        boolean isGitlab = gl != null && uri.getHost().equalsIgnoreCase(gl.getHost()) && port(uri) == port(gl);
        if (isGithub == isGitlab) { throw new IllegalArgumentException("仓库主机不在受信任平台配置中或平台不唯一"); }
        URI matched = isGithub ? gh : gl;
        String basePath = matched.getPath() == null ? "" : matched.getPath();
        String prefix = (isGithub ? basePath.replaceFirst("/api/v3/?$", "") : basePath.replaceFirst("/api/v4/?$", ""))
                .replaceFirst("/$", "") + "/";
        String uriPath = uri.getPath() == null ? "" : uri.getPath();
        if (!uriPath.startsWith(prefix)) { throw new IllegalArgumentException("仓库所在实例路径不匹配"); }
        String name = uriPath.substring(prefix.length()).replaceFirst("/$", "").replaceFirst("\\.git$", "");
        String[] segments = name.split("/", -1);
        if (name.length() > 250 || segments.length < 2 || (isGithub && segments.length != 2)
                || Arrays.stream(segments).anyMatch(part -> !part.matches("[A-Za-z0-9_.-]+") || part.equals("..") || part.equals("."))) {
            throw new IllegalArgumentException("请输入仓库主页链接");
        }
        return new Address(isGithub ? "github" : "gitlab", name,
                scheme + "://" + uri.getRawAuthority().toLowerCase(Locale.ROOT) + prefix + name);
    }

    private static URI configuredBase(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(raw.trim());
            return uri.getHost() == null || uri.getHost().isBlank() ? null : uri;
        }
        catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static int port(URI uri) { return uri.getPort() >= 0 ? uri.getPort() : ("http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443); }
    public long resolve(Address address) {
        try {
            long id = (address.platform.equals("github") ? github : gitlab).resolveId(address.fullName);
            if (id > 0) { return id; }
        } catch (RuntimeException unavailable) {
            // 平台错误可能含内部地址或异常正文，工作台仅返回可操作的说明。
        }
        throw new PlatformUnavailable();
    }
    public static class PlatformUnavailable extends RuntimeException {
        public PlatformUnavailable() { super("无法确认仓库身份，请核对链接和服务端访问权限"); }
    }

    public RepositoryClient client(RepositoryProfile profile) {
        return (profile.platform().equals("github") ? github : gitlab).bound(profile.remoteId(), profile.fullName());
    }
}
