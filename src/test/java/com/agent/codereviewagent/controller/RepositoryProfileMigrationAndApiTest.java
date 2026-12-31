package com.agent.codereviewagent.controller;

import com.agent.codereviewagent.CodeReviewAgentApplication;
import com.agent.codereviewagent.models.dto.RepositoryRequest;
import com.agent.codereviewagent.models.entity.RepositoryProfileEntity;
import com.agent.codereviewagent.models.entity.WorkbenchJob;
import com.agent.codereviewagent.service.GitlabClient;
import com.agent.codereviewagent.service.RepositoryClient;
import com.agent.codereviewagent.service.RepositoryProfile;
import com.agent.codereviewagent.service.RepositoryProfiles;
import com.agent.codereviewagent.service.WorkbenchJobs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 覆盖旧库平滑迁移与密钥回填、审查规则 Prompt 归一校验、配置更新不覆盖密钥及轮换 API。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:sqlite::memory:",
        "review.workbench.token=workbench-secret-token",
        "review.gitlab.base-url=https://120.48.71.174",
        "review.gitlab.webhook-secret=global-fallback-secret"
})
@AutoConfigureMockMvc
class RepositoryProfileMigrationAndApiTest {

    private static final String AUTH = "Bearer workbench-secret-token";
    private static final String SECRET_REGEX = "^[A-Za-z0-9_-]{43}$";
    private static final String PROMPT_ERROR = "审查规则 Prompt 不能包含空字符，且 UTF-8 长度不能超过 64 KiB";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @MockitoBean(name = "githubClient") private RepositoryClient github;
    @MockitoBean private GitlabClient gitlab;
    @MockitoBean private WorkbenchJobs jobs;

    @TempDir Path tempDir;

    @Test
    void upgradingOldRepositoryProfileTableBackfillsGitlabSecretsKeepsGithubNullAndPreservesSecretsAcrossRestart()
            throws Exception {
        Path dbFile = tempDir.resolve("legacy-workbench.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE repository_profile (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        platform TEXT NOT NULL,
                        remote_id INTEGER NOT NULL,
                        full_name TEXT NOT NULL,
                        url TEXT NOT NULL UNIQUE,
                        standard_paths TEXT NOT NULL,
                        spec_paths TEXT NOT NULL,
                        UNIQUE(platform, remote_id)
                    )
                    """);
            statement.execute("""
                    INSERT INTO repository_profile(id, platform, remote_id, full_name, url, standard_paths, spec_paths)
                    VALUES
                      (1, 'gitlab', 701, 'group/sub/order', 'https://120.48.71.174/group/sub/order', 'CODING_STANDARD.md', ''),
                      (2, 'gitlab', 702, 'group/payment', 'https://120.48.71.174/group/payment', '', 'docs/spec'),
                      (3, 'github', 801, 'owner/portal', 'https://github.com/owner/portal', '', '')
                    """);
        }

        String firstGitlabSecret;
        String rotatedSecondSecret;
        try (ConfigurableApplicationContext first = startContext(dbFile)) {
            JdbcTemplate jdbc = first.getBean(JdbcTemplate.class);
            RepositoryProfiles profiles = first.getBean(RepositoryProfiles.class);

            RepositoryProfile order = profiles.get(1);
            RepositoryProfile payment = profiles.get(2);
            RepositoryProfile portal = profiles.get(3);

            assertThat(order.reviewPrompt()).isEmpty();
            assertThat(order.webhookPath()).isEqualTo("/gitlab/webhooks/merge-requests");
            assertThat(order.webhookSecret()).matches(SECRET_REGEX);

            assertThat(payment.reviewPrompt()).isEmpty();
            assertThat(payment.webhookPath()).isEqualTo("/gitlab/webhooks/merge-requests");
            assertThat(payment.webhookSecret()).matches(SECRET_REGEX).isNotEqualTo(order.webhookSecret());

            assertThat(portal.reviewPrompt()).isEmpty();
            assertThat(portal.webhookPath()).isNull();
            assertThat(portal.webhookSecret()).isNull();
            assertThat(jdbc.queryForObject("SELECT webhook_secret FROM repository_profile WHERE id = 3", String.class))
                    .isNull();

            // 既有未声明新列的 7 列 INSERT SQL 仍可正常执行。
            jdbc.update("""
                    INSERT INTO repository_profile(id, platform, remote_id, full_name, url, standard_paths, spec_paths)
                    VALUES (4, 'github', 802, 'owner/legacy-sql', 'https://github.com/owner/legacy-sql', '', '')
                    """);
            assertThat(profiles.get(4).reviewPrompt()).isEmpty();

            firstGitlabSecret = order.webhookSecret();
            profiles.update(1, new RepositoryRequest(
                    order.url(), List.of("CODING_STANDARD.md"), List.of("docs/spec"), "1. 事务方法必须标注在具体业务服务上"));
            rotatedSecondSecret = profiles.rotateWebhookSecret(2).webhookSecret();
            assertThat(rotatedSecondSecret).matches(SECRET_REGEX).isNotEqualTo(payment.webhookSecret());
        }

        // 重启后幂等保持已有密钥与审查规则 Prompt，绝不覆盖。
        try (ConfigurableApplicationContext second = startContext(dbFile)) {
            RepositoryProfiles profiles = second.getBean(RepositoryProfiles.class);
            assertThat(profiles.get(1).webhookSecret()).isEqualTo(firstGitlabSecret);
            assertThat(profiles.get(1).reviewPrompt()).isEqualTo("1. 事务方法必须标注在具体业务服务上");
            assertThat(profiles.get(2).webhookSecret()).isEqualTo(rotatedSecondSecret);
            assertThat(profiles.get(3).webhookSecret()).isNull();
        }
    }

    @Test
    void lifecycleOfReviewPromptAndPerRepositoryGitlabWebhookSecretViaRestApi() throws Exception {
        when(gitlab.resolveId("group/sub1/sub2/service-order")).thenReturn(721L);
        when(github.resolveId("owner/web-app")).thenReturn(901L);

        // 1. 鉴权优先于存在性检查与平台类型校验。
        mvc.perform(post("/api/repositories/9999/webhook-secret"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.msg").value("请使用工作台管理口令解锁"));

        // 2. 创建多级子组纯 IP GitLab 仓库：归一换行符与首尾空白，保留内部多行与缩进，生成 43 位独立密钥。
        JsonNode createdGitlab = json.readTree(mvc.perform(post("/api/repositories")
                        .header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(new RepositoryRequest(
                                "https://120.48.71.174/group/sub1/sub2/service-order.git",
                                List.of("CODING_STANDARD.md"),
                                List.of("docs/spec/"),
                                "  \r\n1. 禁止在循环内查询数据库\r\n   - 批量接口除外\r2. 金额必须使用 BigDecimal  \n"))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");

        long gitlabId = createdGitlab.path("id").asLong();
        String initialSecret = createdGitlab.path("webhookSecret").asText();
        assertThat(createdGitlab.path("fullName").asText()).isEqualTo("group/sub1/sub2/service-order");
        assertThat(createdGitlab.path("reviewPrompt").asText())
                .isEqualTo("1. 禁止在循环内查询数据库\n   - 批量接口除外\n2. 金额必须使用 BigDecimal");
        assertThat(createdGitlab.path("webhookPath").asText()).isEqualTo("/gitlab/webhooks/merge-requests");
        assertThat(initialSecret).matches(SECRET_REGEX);

        // 3. 创建 GitHub 仓库：空白 Prompt 归一为 ""，webhookPath 与 webhookSecret 均为 null。
        JsonNode createdGithub = json.readTree(mvc.perform(post("/api/repositories")
                        .header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(new RepositoryRequest(
                                "https://github.com/owner/web-app",
                                List.of(),
                                List.of(),
                                "   \r\n\t  "))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");

        long githubId = createdGithub.path("id").asLong();
        assertThat(createdGithub.path("reviewPrompt").asText()).isEmpty();
        assertThat(createdGithub.get("webhookPath").isNull()).isTrue();
        assertThat(createdGithub.get("webhookSecret").isNull()).isTrue();

        // 4. 修改配置（含更新与清空 reviewPrompt）不覆盖已有的 webhookSecret。
        String exact64KiB = "a".repeat(65536);
        JsonNode updated64KiB = json.readTree(mvc.perform(put("/api/repositories/" + gitlabId)
                        .header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(new RepositoryRequest(
                                "https://120.48.71.174/group/sub1/sub2/service-order",
                                List.of("docs/coding.md"),
                                List.of(),
                                exact64KiB))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(updated64KiB.path("reviewPrompt").asText()).hasSize(65536);
        assertThat(updated64KiB.path("webhookSecret").asText()).isEqualTo(initialSecret);

        JsonNode cleared = json.readTree(mvc.perform(put("/api/repositories/" + gitlabId)
                        .header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(new RepositoryRequest(
                                "https://120.48.71.174/group/sub1/sub2/service-order",
                                List.of("docs/coding.md"),
                                List.of(),
                                "   \n  "))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(cleared.path("reviewPrompt").asText()).isEmpty();
        assertThat(cleared.path("webhookSecret").asText()).isEqualTo(initialSecret);

        // 5. 含空字符 '\u0000'（含首尾空字符）或 UTF-8 超过 65536 字节返回 400 且不破坏已保存配置。
        mvc.perform(put("/api/repositories/" + gitlabId)
                        .header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(new RepositoryRequest(
                                "https://120.48.71.174/group/sub1/sub2/service-order",
                                List.of("docs/coding.md"),
                                List.of(),
                                "保留的重要规则"))))
                .andExpect(status().isOk());

        for (String invalidPrompt : List.of("\u0000开头空字符", "中间\u0000空字符", "结尾空字符\u0000", "\u0000", "规".repeat(21846))) {
            assertThat(invalidPrompt.indexOf('\u0000') >= 0
                    || invalidPrompt.getBytes(StandardCharsets.UTF_8).length > 65536).isTrue();
            mvc.perform(put("/api/repositories/" + gitlabId)
                            .header("Authorization", AUTH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsBytes(new RepositoryRequest(
                                    "https://120.48.71.174/group/sub1/sub2/service-order",
                                    List.of("other.md"),
                                    List.of(),
                                    invalidPrompt))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.msg").value(PROMPT_ERROR));
        }

        JsonNode preserved = json.readTree(mvc.perform(get("/api/repositories/" + gitlabId)
                        .header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(preserved.path("reviewPrompt").asText()).isEqualTo("保留的重要规则");
        assertThat(preserved.path("standardPaths").get(0).asText()).isEqualTo("docs/coding.md");
        assertThat(preserved.path("webhookSecret").asText()).isEqualTo(initialSecret);

        // 6. 重新生成密钥端点：不存在返 404，GitHub 返 400，GitLab 返 200 并立即对 Webhook 生效。
        mvc.perform(post("/api/repositories/99999/webhook-secret").header("Authorization", AUTH))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.msg").value("仓库不存在"));

        mvc.perform(post("/api/repositories/" + githubId + "/webhook-secret").header("Authorization", AUTH))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.msg").value("仅 GitLab 仓库支持独立 Webhook 密钥"));

        JsonNode rotated = json.readTree(mvc.perform(post("/api/repositories/" + gitlabId + "/webhook-secret")
                        .header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");
        String nextSecret = rotated.path("webhookSecret").asText();
        assertThat(nextSecret).matches(SECRET_REGEX).isNotEqualTo(initialSecret);
        assertThat(rotated.path("reviewPrompt").asText()).isEqualTo("保留的重要规则");

        when(jobs.webhook(any(RepositoryProfile.class), eq(18L), eq("commit-18")))
                .thenReturn(new WorkbenchJob(1, gitlabId, 18, "commit-18", "QUEUED", "webhook", null,
                        "2026-12-31T00:00:00Z", null));
        String mrHookPayload = """
                {"object_kind":"merge_request","project":{"id":721},
                 "object_attributes":{"action":"reopen","iid":18,"last_commit":{"id":"commit-18"}}}
                """;
        mvc.perform(post("/gitlab/webhooks/merge-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", initialSecret)
                        .content(mrHookPayload))
                .andExpect(status().isForbidden());
        mvc.perform(post("/gitlab/webhooks/merge-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", nextSecret)
                        .content(mrHookPayload))
                .andExpect(status().isAccepted());

        // 7. toString 脱敏保护，防止日志或调试字符串泄漏真实密钥。
        RepositoryProfile sample = new RepositoryProfile(
                gitlabId, "gitlab", 721, "group/sub1/sub2/service-order",
                "https://120.48.71.174/group/sub1/sub2/service-order",
                List.of(), List.of(), "规则", "/gitlab/webhooks/merge-requests", nextSecret, List.of());
        RepositoryProfileEntity entity = new RepositoryProfileEntity();
        entity.setId(gitlabId);
        entity.setWebhookSecret(nextSecret);
        assertThat(sample.toString()).doesNotContain(nextSecret).contains("[REDACTED]");
        assertThat(entity.toString()).doesNotContain(nextSecret);
    }

    private static ConfigurableApplicationContext startContext(Path database) {
        return new SpringApplicationBuilder(CodeReviewAgentApplication.class)
                .web(WebApplicationType.NONE)
                .run("--spring.datasource.url=jdbc:sqlite:" + database.toAbsolutePath(),
                        "--spring.autoconfigure.exclude=" + ServletWebServerFactoryAutoConfiguration.class.getName(),
                        "--spring.main.banner-mode=off",
                        "--review.gitlab.base-url=https://120.48.71.174");
    }
}
