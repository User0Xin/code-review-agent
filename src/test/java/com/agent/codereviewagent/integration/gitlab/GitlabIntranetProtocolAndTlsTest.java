package com.agent.codereviewagent.integration.gitlab;

import com.agent.codereviewagent.config.GithubProperties;
import com.agent.codereviewagent.config.GitlabProperties;
import com.agent.codereviewagent.integration.github.GithubClient;
import com.agent.codereviewagent.service.GitlabClient;
import com.agent.codereviewagent.service.RepositoryAccess;
import com.agent.codereviewagent.service.RepositoryClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证内网 GitLab HTTP/HTTPS 协议匹配、多级子组与纯 IP 自签/私有 CA TLS 连接及全局 SSLContext 隔离。 */
@ExtendWith(OutputCaptureExtension.class)
class GitlabIntranetProtocolAndTlsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROTOCOL_ERROR =
            "仓库链接必须是受信任平台的仓库地址（GitHub 仅支持 HTTPS；GitLab 仅在服务端配置为 HTTP 时允许同源 HTTP）";

    @TempDir Path tempDir;

    @Test
    void repositoryAccessSupportsSubgroupsPureIpAndIntranetHttpOnlyWhenGitlabBaseUrlUsesHttp() {
        RepositoryClient github = mock(RepositoryClient.class);
        GitlabClient gitlab = mock(GitlabClient.class);
        GithubProperties ghProps = new GithubProperties();
        GitlabProperties glProps = new GitlabProperties();
        RepositoryAccess access = new RepositoryAccess(github, gitlab, ghProps, glProps);

        // 1. GitLab 未配置时绝不抛空指针，仅接受 GitHub HTTPS 链接，拒绝 GitHub HTTP 与多级路径。
        assertThat(access.address("https://github.com/owner/repo.git"))
                .isEqualTo(new RepositoryAccess.Address("github", "owner/repo", "https://github.com/owner/repo"));
        assertThatThrownBy(() -> access.address("http://github.com/owner/repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(PROTOCOL_ERROR);
        assertThatThrownBy(() -> access.address("https://github.com/owner/sub/repo"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> access.address("https://120.48.71.174/group/repo"))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. GitLab 配置为 HTTPS（纯 IPv4 + 多级子组）：允许 HTTPS，拒绝 HTTP。
        glProps.setBaseUrl("https://120.48.71.174/api/v4");
        assertThat(access.address("https://120.48.71.174/group/sub1/sub2/service-order.git"))
                .isEqualTo(new RepositoryAccess.Address(
                        "gitlab",
                        "group/sub1/sub2/service-order",
                        "https://120.48.71.174/group/sub1/sub2/service-order"));
        assertThatThrownBy(() -> access.address("http://120.48.71.174/group/sub1/sub2/service-order"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(PROTOCOL_ERROR);

        // 3. GitLab 配置为内网 HTTP（含非标端口与上下文路径）：保留小写 http:// 协议头，同时兼容显式同端口 https://。
        glProps.setBaseUrl("http://10.20.30.40:18080/gitlab/api/v4");
        assertThat(access.address("HTTP://10.20.30.40:18080/gitlab/dept/team/payment/"))
                .isEqualTo(new RepositoryAccess.Address(
                        "gitlab",
                        "dept/team/payment",
                        "http://10.20.30.40:18080/gitlab/dept/team/payment"));
        assertThat(access.address("https://10.20.30.40:18080/gitlab/dept/team/payment"))
                .isEqualTo(new RepositoryAccess.Address(
                        "gitlab",
                        "dept/team/payment",
                        "https://10.20.30.40:18080/gitlab/dept/team/payment"));
        assertThatThrownBy(() -> access.address("http://10.20.30.40:19090/gitlab/dept/team/payment"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(PROTOCOL_ERROR);
        assertThatThrownBy(() -> access.address("http://github.com/owner/repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(PROTOCOL_ERROR);
    }

    @Test
    void pureIpNoSanSelfSignedHttpsWorksWithSkipTlsVerifyAcrossBothGitlabClientsWithoutPollutingGlobalSsl(
            CapturedOutput output) throws Exception {
        SSLContext defaultBefore = SSLContext.getDefault();
        TlsFixture server = startHttpsGitlab("CN=intranet-gitlab.local", null);
        try {
            String baseUrl = "https://127.0.0.1:" + server.port();

            // 1. 默认 skip-tls-verify=false：两个 GitLab 客户端均拒绝不受信任的自签证书，且工作台错误已脱敏。
            GitlabProperties strictProps = gitlabProps(baseUrl);
            RestGitlabClient strictRest = new RestGitlabClient(strictProps, JSON);
            GitlabRevisionClient strictRevision = new GitlabRevisionClient(strictProps, JSON);
            assertThatThrownBy(() -> strictRest.resolveId("group/sub/order"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> strictRevision.findBySourceBranch(721, "code-review/standards-1"))
                    .isInstanceOf(IllegalStateException.class);

            RepositoryAccess strictAccess = new RepositoryAccess(
                    mock(RepositoryClient.class), strictRest, new GithubProperties(), strictProps);
            assertThatThrownBy(() -> strictAccess.resolve(
                    new RepositoryAccess.Address("gitlab", "group/sub/order", baseUrl + "/group/sub/order")))
                    .isInstanceOf(RepositoryAccess.PlatformUnavailable.class)
                    .hasMessage("无法确认仓库身份，请核对链接和服务端访问权限");

            // 2. 开启 skip-tls-verify=true（即使同时配有无效 ca-cert-path 也以 skip-tls-verify=true 为准）：
            //    对纯 IP 无 SAN 自签证书，RestGitlabClient 与 GitlabRevisionClient 均正常工作，并打印 WARN 日志。
            GitlabProperties skipProps = gitlabProps(baseUrl);
            skipProps.setSkipTlsVerify(true);
            skipProps.setCaCertPath(tempDir.resolve("ignored-when-skip-true.pem").toString());
            var sharedHttp = GitlabHttpClients.create(skipProps);
            assertThat(output.getOut()).contains("WARN").contains("skip-tls-verify=true");

            RestGitlabClient skipRest = new RestGitlabClient(skipProps, JSON, sharedHttp);
            GitlabRevisionClient skipRevision = new GitlabRevisionClient(skipProps, JSON, sharedHttp);
            assertThat(skipRest.resolveId("group/sub/order")).isEqualTo(721L);
            assertThat(skipRest.bound(721L, "group/sub/order").defaultBranch(721L)).isEqualTo("main");
            assertThat(skipRevision.findBySourceBranch(721L, "code-review/standards-1")).isEmpty();
            assertThat(skipRevision.get(721L, 88L).state()).isEqualTo("opened");

            // 3. 全局默认 SSLContext、系统属性及 GithubClient 均未被污染。
            assertThat(SSLContext.getDefault()).isSameAs(defaultBefore);
            assertThat(System.getProperty("jdk.internal.httpclient.disableHostnameVerification")).isNull();

            GithubProperties ghProps = new GithubProperties();
            ghProps.setBaseUrl(baseUrl);
            ghProps.setToken("gh-token");
            GithubClient githubClient = new GithubClient(ghProps, JSON);
            assertThatThrownBy(() -> githubClient.resolveId("owner/repo"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("GitHub 连接失败");
        }
        finally {
            server.stop();
        }
    }

    @Test
    void caCertPathTrustsConfiguredPemAcrossBothGitlabClientsPreservesHostnameCheckAndSanitizesBadPemErrors()
            throws Exception {
        TlsFixture ipSanServer = startHttpsGitlab("CN=127.0.0.1", "SAN=ip:127.0.0.1");
        TlsFixture wrongSanServer = startHttpsGitlab("CN=other.internal", "SAN=dns:other.internal");
        try {
            String ipSanBaseUrl = "https://127.0.0.1:" + ipSanServer.port();
            Path bundlePem = tempDir.resolve("gitlab-ca-bundle.pem");
            // 支持单个或多个 PEM X.509 证书拼接包。
            Files.writeString(bundlePem, ipSanServer.pem() + "\n" + wrongSanServer.pem(), StandardCharsets.UTF_8);

            // 1. 未配置 ca-cert-path 时失败；配置 ca-cert-path 后双客户端均握手成功。
            GitlabProperties trustedProps = gitlabProps(ipSanBaseUrl);
            trustedProps.setCaCertPath(bundlePem.toString());
            var trustedHttp = GitlabHttpClients.create(trustedProps);
            RestGitlabClient trustedRest = new RestGitlabClient(trustedProps, JSON, trustedHttp);
            GitlabRevisionClient trustedRevision = new GitlabRevisionClient(trustedProps, JSON, trustedHttp);

            assertThat(trustedRest.resolveId("group/sub/order")).isEqualTo(721L);
            assertThat(trustedRevision.get(721L, 88L).iid()).isEqualTo(88L);

            // 2. ca-cert-path 仍保留主机名 / IP SAN 校验：证书已信任但 SAN 不匹配 127.0.0.1 时拒绝连接。
            GitlabProperties wrongHostProps = gitlabProps("https://127.0.0.1:" + wrongSanServer.port());
            wrongHostProps.setCaCertPath(bundlePem.toString());
            RestGitlabClient wrongHostClient = new RestGitlabClient(wrongHostProps, JSON);
            assertThatThrownBy(() -> wrongHostClient.resolveId("group/sub/order"))
                    .isInstanceOf(IllegalStateException.class);

            // 3. 文件不存在或非有效 X.509 PEM 时快速失败，且不泄漏文件内容。
            GitlabProperties missingFileProps = gitlabProps(ipSanBaseUrl);
            missingFileProps.setCaCertPath(tempDir.resolve("missing-ca.pem").toString());
            assertThatThrownBy(() -> GitlabHttpClients.create(missingFileProps))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("review.gitlab.ca-cert-path");

            Path corruptedPem = tempDir.resolve("corrupted.pem");
            Files.writeString(corruptedPem,
                    "-----BEGIN CERTIFICATE-----\nSENSITIVE_PEM_BODY_MUST_NOT_LEAK\n-----END CERTIFICATE-----\n",
                    StandardCharsets.UTF_8);
            GitlabProperties badPemProps = gitlabProps(ipSanBaseUrl);
            badPemProps.setCaCertPath(corruptedPem.toString());
            assertThatThrownBy(() -> GitlabHttpClients.create(badPemProps))
                    .isInstanceOf(IllegalStateException.class)
                    .satisfies(error -> assertThat(error.getMessage())
                            .contains("review.gitlab.ca-cert-path")
                            .doesNotContain("SENSITIVE_PEM_BODY_MUST_NOT_LEAK"));
        }
        finally {
            ipSanServer.stop();
            wrongSanServer.stop();
        }
    }

    private static GitlabProperties gitlabProps(String baseUrl) {
        GitlabProperties props = new GitlabProperties();
        props.setBaseUrl(baseUrl);
        props.setToken("intranet-gitlab-token");
        props.setProjectId(721L);
        return props;
    }

    private TlsFixture startHttpsGitlab(String dname, String sanExtension) throws Exception {
        Path keystorePath = Files.createTempFile(tempDir, "gitlab-tls-", ".p12");
        Files.deleteIfExists(keystorePath);
        Path javaBin = Path.of(System.getProperty("java.home"), "bin");
        String keytool = Files.exists(javaBin.resolve("keytool.exe"))
                ? javaBin.resolve("keytool.exe").toString()
                : javaBin.resolve("keytool").toString();

        List<String> command = sanExtension == null
                ? List.of(keytool, "-genkeypair", "-alias", "gitlab", "-keyalg", "RSA", "-keysize", "2048",
                        "-sigalg", "SHA256withRSA", "-dname", dname, "-validity", "2",
                        "-keystore", keystorePath.toString(), "-storetype", "PKCS12", "-storepass", "changeit")
                : List.of(keytool, "-genkeypair", "-alias", "gitlab", "-keyalg", "RSA", "-keysize", "2048",
                        "-sigalg", "SHA256withRSA", "-dname", dname, "-ext", sanExtension, "-validity", "2",
                        "-keystore", keystorePath.toString(), "-storetype", "PKCS12", "-storepass", "changeit");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String toolOutput = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("keytool failed: %s", toolOutput).isZero();

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keystorePath)) {
            keyStore.load(input, "changeit".toCharArray());
        }
        X509Certificate cert = (X509Certificate) keyStore.getCertificate("gitlab");
        String pem = "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(cert.getEncoded())
                + "\n-----END CERTIFICATE-----\n";

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, "changeit".toCharArray());
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(), null, new SecureRandom());

        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        server.createContext("/api/v4/", GitlabIntranetProtocolAndTlsTest::respondGitlab);
        server.start();
        return new TlsFixture(server, pem);
    }

    private static void respondGitlab(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        int status = 200;
        String body;
        String privateToken = exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN");
        String bearer = exchange.getRequestHeaders().getFirst("Authorization");
        boolean oauthAuthorized = "Bearer oauth-gitlab-token".equals(bearer);
        boolean patAuthorized = "intranet-gitlab-token".equals(privateToken);
        if (!patAuthorized && !oauthAuthorized) {
            status = 401;
            body = "{\"message\":\"401 Unauthorized\"}";
        }
        else {
            body = switch (path) {
                case "/api/v4/projects/group%2Fsub%2Forder" ->
                        "{\"id\":721,\"path_with_namespace\":\"group/sub/order\"}";
                case "/api/v4/projects/721" ->
                        "{\"id\":721,\"default_branch\":\"main\"}";
                case "/api/v4/projects/721/merge_requests" ->
                        "[]";
                case "/api/v4/projects/721/merge_requests/88" ->
                        "{\"iid\":88,\"state\":\"opened\"}";
                default -> {
                    status = 404;
                    yield "{}";
                }
            };
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private record TlsFixture(HttpsServer server, String pem) {
        int port() { return server.getAddress().getPort(); }
        void stop() { server.stop(0); }
    }

    @Test
    void supportsOAuthBearerTokensWhenPrivateTokenHeaderReturnsUnauthorized() throws Exception {
        TlsFixture fixture = startHttpsGitlab("CN=127.0.0.1", null);
        try {
            GitlabProperties props = new GitlabProperties();
            props.setBaseUrl("https://127.0.0.1:" + fixture.port());
            props.setToken("oauth-gitlab-token");
            props.setProjectId(721);
            props.setSkipTlsVerify(true);
            ObjectMapper json = new ObjectMapper();

            RestGitlabClient rest = new RestGitlabClient(props, json);
            GitlabRevisionClient revision = new GitlabRevisionClient(props, json);
            assertThat(rest.resolveId("group/sub/order")).isEqualTo(721L);
            assertThat(rest.bound(721L, "group/sub/order").defaultBranch(721L)).isEqualTo("main");
            assertThat(revision.get(721L, 88L).iid()).isEqualTo(88L);
        }
        finally {
            fixture.stop();
        }
    }
}
