package com.agent.codereviewagent.integration.gitlab;

import com.agent.codereviewagent.config.GitlabProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collection;

/**
 * 构造仅作用于 GitLab 出站适配器的 HttpClient。
 * 自定义信任配置只绑定在此实例的独立 SSLContext 上，不修改 JVM 全局默认 SSLContext 或系统属性。
 */
public final class GitlabHttpClients {

    private static final Logger LOG = LoggerFactory.getLogger(GitlabHttpClients.class);
    private static final String PEM_BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String PEM_END = "-----END CERTIFICATE-----";

    private GitlabHttpClients() {
    }

    /**
     * 同时携带 PRIVATE-TOKEN 与 Authorization: Bearer，单次请求即可兼容 GitLab 个人/项目/群组访问令牌与 OAuth2 访问令牌（如 glab 登录令牌），
     * 且不在 401 时重放非幂等写请求。
     */
    public static HttpResponse<String> send(HttpClient http, GitlabProperties properties,
                                            String method, URI uri, String jsonBody)
            throws IOException, InterruptedException {
        String raw = properties.getToken().trim();
        String token = raw.regionMatches(true, 0, "Bearer ", 0, 7) ? raw.substring(7).trim() : raw;
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(properties.getRequestTimeout())
                .header("PRIVATE-TOKEN", token)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method(method, jsonBody == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public static HttpClient create(GitlabProperties properties) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1);
        if (properties != null && properties.isSkipTlsVerify()) {
            LOG.warn("已启用 review.gitlab.skip-tls-verify=true，GitLab 出站客户端将跳过 TLS 证书与主机名校验");
            builder.sslContext(insecureSslContext());
        }
        else if (properties != null && properties.getCaCertPath() != null && !properties.getCaCertPath().isBlank()) {
            builder.sslContext(caCertSslContext(properties.getCaCertPath().trim()));
        }
        return builder.build();
    }

    private static SSLContext insecureSslContext() {
        // 继承 X509ExtendedTrustManager 以覆盖含 SSLEngine/Socket 的校验入口，仅在当前客户端放行无 SAN 的内网纯 IP 自签证书。
        TrustManager trustAll = new X509ExtendedTrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            }
        };
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trustAll}, new SecureRandom());
            return context;
        }
        catch (GeneralSecurityException exception) {
            throw new IllegalStateException("初始化 GitLab TLS 上下文失败");
        }
    }

    private static SSLContext caCertSslContext(String rawPath) {
        Path certFile;
        try {
            certFile = Path.of(rawPath);
        }
        catch (InvalidPathException exception) {
            throw new IllegalStateException("GitLab CA 证书路径配置无效，请检查 review.gitlab.ca-cert-path");
        }
        if (!Files.isRegularFile(certFile) || !Files.isReadable(certFile)) {
            throw new IllegalStateException("GitLab CA 证书文件不存在或不可读，请检查 review.gitlab.ca-cert-path");
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(certFile);
        }
        catch (IOException exception) {
            throw new IllegalStateException("读取 GitLab CA 证书文件失败，请检查 review.gitlab.ca-cert-path");
        }
        String pemText = new String(bytes, StandardCharsets.UTF_8);
        int beginCount = countOccurrences(pemText, PEM_BEGIN);
        int endCount = countOccurrences(pemText, PEM_END);
        if (beginCount <= 0 || beginCount != endCount) {
            throw new IllegalStateException("GitLab CA 证书不是有效的 PEM 格式 X.509 证书，请检查 review.gitlab.ca-cert-path");
        }
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certificates = factory.generateCertificates(new ByteArrayInputStream(bytes));
            if (certificates.size() != beginCount
                    || certificates.stream().anyMatch(cert -> !(cert instanceof X509Certificate))) {
                throw new IllegalStateException("GitLab CA 证书不是有效的 PEM 格式 X.509 证书，请检查 review.gitlab.ca-cert-path");
            }
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            int index = 0;
            for (Certificate certificate : certificates) {
                keyStore.setCertificateEntry("gitlab-ca-" + (++index), certificate);
            }
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(keyStore);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustManagers.getTrustManagers(), new SecureRandom());
            return context;
        }
        catch (IllegalStateException invalid) {
            throw invalid;
        }
        catch (IOException | GeneralSecurityException exception) {
            // 脱敏处理，不拼入可能携带证书文件正文的底层异常消息。
            throw new IllegalStateException("GitLab CA 证书不是有效的 PEM 格式 X.509 证书，请检查 review.gitlab.ca-cert-path");
        }
    }

    private static int countOccurrences(String text, String marker) {
        int count = 0;
        int from = 0;
        while (true) {
            int found = text.indexOf(marker, from);
            if (found < 0) {
                return count;
            }
            count++;
            from = found + marker.length();
        }
    }
}
