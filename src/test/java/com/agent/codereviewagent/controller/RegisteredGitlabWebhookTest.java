package com.agent.codereviewagent.controller;

import com.agent.codereviewagent.models.entity.WorkbenchJob;
import com.agent.codereviewagent.service.MergeRequestReviewService;
import com.agent.codereviewagent.service.RepositoryProfile;
import com.agent.codereviewagent.service.RepositoryProfiles;
import com.agent.codereviewagent.service.WorkbenchJobs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RegisteredGitlabWebhookTest {
    @Test
    void newlyRegisteredRepositoryUsesAuthenticatedJobRouteInsteadOfTheLegacySynchronousPath() throws Exception {
        var review = mock(MergeRequestReviewService.class);
        var profiles = mock(RepositoryProfiles.class);
        var jobs = mock(WorkbenchJobs.class);
        var profile = new RepositoryProfile(11, "gitlab", 701, "team/test", "https://gitlab.test/team/test",
                List.of(), List.of(), List.of());
        when(profiles.find("gitlab", 701)).thenReturn(Optional.of(profile));
        when(jobs.webhook(profile, 7, "sha")).thenReturn(new WorkbenchJob(4, 11, 7, "sha", "QUEUED",
                "webhook", null, "2026-01-01T00:00:00Z", null));
        var mvc = MockMvcBuilders.standaloneSetup(new ReviewWebhookController(review, profiles, jobs, "test")).build();
        var event = post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                .header("X-Gitlab-Event", "Merge Request Hook").content("""
                        {"object_kind":"merge_request","project":{"id":701},
                         "object_attributes":{"action":"open","iid":7,"last_commit":{"id":"sha"}}}
                        """);
        mvc.perform(event).andExpect(status().isForbidden());
        verifyNoInteractions(jobs);
        mvc.perform(event.header("X-Gitlab-Token", "test")).andExpect(status().isAccepted());
        verify(jobs).webhook(profile, 7, "sha");
        verifyNoInteractions(review);
    }

    @Test
    void perRepositoryWebhookSecretOverridesGlobalSecretAndRotationInvalidatesOldSecretImmediately() throws Exception {
        var review = mock(MergeRequestReviewService.class);
        var profiles = mock(RepositoryProfiles.class);
        var jobs = mock(WorkbenchJobs.class);
        String firstSecret = RepositoryProfiles.generateWebhookSecret();
        String rotatedSecret = RepositoryProfiles.generateWebhookSecret();
        var current = new AtomicReference<>(new RepositoryProfile(
                12, "gitlab", 702, "group/sub/order", "https://120.48.71.174/group/sub/order",
                List.of(), List.of(), "", RepositoryProfiles.GITLAB_WEBHOOK_PATH, firstSecret, List.of()));
        when(profiles.find("gitlab", 702)).thenAnswer(invocation -> Optional.of(current.get()));
        when(jobs.webhook(any(RepositoryProfile.class), eq(9L), eq("head-1")))
                .thenReturn(new WorkbenchJob(8, 12, 9, "head-1", "QUEUED", "webhook", null, "2026-01-01T00:00:00Z", null));

        var mvc = MockMvcBuilders.standaloneSetup(
                new ReviewWebhookController(review, profiles, jobs, "different-global-secret")).build();
        String payload = """
                {"object_kind":"merge_request","project":{"id":702},
                 "object_attributes":{"action":"open","iid":9,"last_commit":{"id":"head-1"}}}
                """;

        // 缺失或误用全局密钥均返回 403；使用该仓库自己的独立密钥即使与全局密钥不同也能返回 202。
        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook").content(payload))
                .andExpect(status().isForbidden());
        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", "different-global-secret").content(payload))
                .andExpect(status().isForbidden());
        verifyNoInteractions(jobs);

        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", firstSecret).content(payload))
                .andExpect(status().isAccepted());
        verify(jobs, times(1)).webhook(any(RepositoryProfile.class), eq(9L), eq("head-1"));

        // 轮换密钥后旧密钥立即 403，新密钥立即 202。
        current.set(new RepositoryProfile(
                12, "gitlab", 702, "group/sub/order", "https://120.48.71.174/group/sub/order",
                List.of(), List.of(), "", RepositoryProfiles.GITLAB_WEBHOOK_PATH, rotatedSecret, List.of()));
        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", firstSecret).content(payload))
                .andExpect(status().isForbidden());
        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", rotatedSecret).content(payload))
                .andExpect(status().isAccepted());
        verify(jobs, times(2)).webhook(any(RepositoryProfile.class), eq(9L), eq("head-1"));
        verifyNoInteractions(review);
    }

    @Test
    void registeredRepositoryWithoutAnySecretFailsClosedWith503() throws Exception {
        var review = mock(MergeRequestReviewService.class);
        var profiles = mock(RepositoryProfiles.class);
        var jobs = mock(WorkbenchJobs.class);
        var profile = new RepositoryProfile(15, "gitlab", 705, "team/no-secret", "https://gitlab.test/team/no-secret",
                List.of(), List.of(), "", RepositoryProfiles.GITLAB_WEBHOOK_PATH, "   ", List.of());
        when(profiles.find("gitlab", 705)).thenReturn(Optional.of(profile));
        var mvc = MockMvcBuilders.standaloneSetup(new ReviewWebhookController(review, profiles, jobs, "")).build();

        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", "anything")
                        .content("""
                                {"object_kind":"merge_request","project":{"id":705},
                                 "object_attributes":{"action":"open","iid":3,"last_commit":{"id":"sha"}}}
                                """))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(jobs, review);
    }

    @ParameterizedTest
    @ValueSource(strings = {"open", "reopen", "update"})
    void triggersAsyncJobOnOpenReopenAndCodeUpdate(String action) throws Exception {
        var review = mock(MergeRequestReviewService.class);
        var profiles = mock(RepositoryProfiles.class);
        var jobs = mock(WorkbenchJobs.class);
        String repoSecret = RepositoryProfiles.generateWebhookSecret();
        var profile = new RepositoryProfile(16, "gitlab", 706, "team/service", "https://gitlab.test/team/service",
                List.of(), List.of(), "", RepositoryProfiles.GITLAB_WEBHOOK_PATH, repoSecret, List.of());
        when(profiles.find("gitlab", 706)).thenReturn(Optional.of(profile));
        when(jobs.webhook(profile, 5, "head-sha")).thenReturn(new WorkbenchJob(9, 16, 5, "head-sha", "QUEUED",
                "webhook", null, "2026-01-01T00:00:00Z", null));
        var mvc = MockMvcBuilders.standaloneSetup(new ReviewWebhookController(review, profiles, jobs, "")).build();

        String oldrevField = "update".equals(action) ? "\"oldrev\":\"prev-sha\"," : "";
        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", repoSecret)
                        .content("""
                                {"object_kind":"merge_request","project":{"id":706},
                                 "object_attributes":{"action":"%s",%s"iid":5,"last_commit":{"id":"head-sha"}}}
                                """.formatted(action, oldrevField)))
                .andExpect(status().isAccepted());
        verify(jobs).webhook(profile, 5, "head-sha");
        verifyNoInteractions(review);
    }

    @ParameterizedTest
    @ValueSource(strings = {"update", "close", "merge"})
    void nonTriggerActionsOnRegisteredRepositoryReturn200WithoutEnqueuingOrFallingBackToLegacy(String action) throws Exception {
        var review = mock(MergeRequestReviewService.class);
        var profiles = mock(RepositoryProfiles.class);
        var jobs = mock(WorkbenchJobs.class);
        String repoSecret = RepositoryProfiles.generateWebhookSecret();
        var profile = new RepositoryProfile(17, "gitlab", 707, "team/service", "https://gitlab.test/team/service",
                List.of(), List.of(), "", RepositoryProfiles.GITLAB_WEBHOOK_PATH, repoSecret, List.of());
        when(profiles.find("gitlab", 707)).thenReturn(Optional.of(profile));
        var mvc = MockMvcBuilders.standaloneSetup(new ReviewWebhookController(review, profiles, jobs, "")).build();

        mvc.perform(post("/gitlab/webhooks/merge-requests").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Token", repoSecret)
                        .content("""
                                {"object_kind":"merge_request","project":{"id":707},
                                 "object_attributes":{"action":"%s","oldrev":"   ","iid":5,"last_commit":{"id":"head-sha"}}}
                                """.formatted(action)))
                .andExpect(status().isOk());
        verifyNoInteractions(jobs, review);
    }
}
