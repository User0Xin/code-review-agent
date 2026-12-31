package com.agent.codereviewagent.integration.gitlab;

import com.agent.codereviewagent.config.GitlabProperties;
import com.agent.codereviewagent.service.DiffNotReadyException;
import com.agent.codereviewagent.service.DiffVersionChangedException;
import com.agent.codereviewagent.service.DiscussionMissingException;
import com.agent.codereviewagent.service.GitlabClient;
import com.agent.codereviewagent.service.VersionCheckFailedException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/** GitLab REST v4 适配器。库内 discussionId 保存首条 note 的数字 ID。 */
@Component
public class RestGitlabClient implements GitlabClient {

    private final GitlabProperties properties;
    private final ObjectMapper json;
    private final HttpClient http;
    private final Long boundProject;
    private Long currentUserId;

    public RestGitlabClient(GitlabProperties properties, ObjectMapper json) {
        this(properties, json, GitlabHttpClients.create(properties), null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RestGitlabClient(GitlabProperties properties, ObjectMapper json,
                            @org.springframework.beans.factory.annotation.Qualifier("gitlabHttpClient") HttpClient http) {
        this(properties, json, http, null);
    }
    private RestGitlabClient(GitlabProperties properties, ObjectMapper json, HttpClient http, Long boundProject) {
        this.properties = properties;
        this.json = json;
        this.http = http;
        this.boundProject = boundProject;
    }

    @Override
    public long resolveId(String fullName) {
        JsonNode project = get("/projects/" + encode(fullName));
        if (!fullName.equalsIgnoreCase(project.path("path_with_namespace").asText()) || !project.path("id").isIntegralNumber()
                || !project.path("id").canConvertToLong()) { throw new IllegalStateException("GitLab 仓库身份不匹配"); }
        return project.path("id").asLong();
    }

    @Override
    public GitlabClient bound(long id, String fullName) { return new RestGitlabClient(properties,json,http,id); }

    @Override
    public Change change(long id, long number) {
        JsonNode mr = get(mergeRequest(id,number));
        return new Change(refs(mr).orElseThrow(DiffNotReadyException::new), mr.path("description").asText(""));
    }

    @Override
    public Optional<DiffRefs> diffRefs(long projectId, long mergeRequestIid) {
        return refs(get(mergeRequest(projectId, mergeRequestIid)));
    }

    private static Optional<DiffRefs> refs(JsonNode mr) {
        JsonNode refs = mr.path("diff_refs");
        String head = refs.path("head_sha").asText("");
        String base = refs.path("base_sha").asText("");
        String start = refs.path("start_sha").asText("");
        if (head.isBlank() || base.isBlank() || start.isBlank()) { return Optional.empty(); }
        return Optional.of(new DiffRefs(head, base, start));
    }

    /** 以不可变 diff version 固定本次提交，拒绝 GitLab 因大小限制裁掉的差异。 */
    @Override
    public String readDiff(long projectId, long mergeRequestIid, String headSha) {
        return readDiffVersion(projectId, mergeRequestIid, new DiffRefs(headSha), false).toString();
    }

    @Override
    public String readDiff(long projectId, long mergeRequestIid, DiffRefs refs) {
        return readDiffVersion(projectId, mergeRequestIid, refs, true).toString();
    }

    private JsonNode readDiffVersion(long projectId, long mergeRequestIid, DiffRefs refs, boolean exact) {
        String mergeRequest = mergeRequest(projectId, mergeRequestIid);
        for (JsonNode version : list(mergeRequest + "/versions")) {
            if (!matchesVersion(version, refs, exact)) { continue; }
            JsonNode detail = get(mergeRequest + "/versions/" + version.path("id").asLong());
            JsonNode diffs = detail.path("diffs");
            String size = detail.path("real_size").asText();
            String state = detail.path("state").asText();
            // 只有 GitLab 明确报告文件数为零时，才把 without_files 视为完整的空差异。
            boolean complete = "collected".equals(state) || ("without_files".equals(state)
                    && "0".equals(size) && diffs.isArray() && diffs.size() == 0);
            if (!matchesVersion(detail, refs, exact)
                    || !complete
                    || !diffs.isArray() || !size.matches("[0-9]+")
                    || !size.equals(Integer.toString(diffs.size()))) {
                throw new IllegalStateException("GitLab diff 版本尚未完整收集或已被截断");
            }
            for (JsonNode diff : diffs) {
                if (diff.path("collapsed").asBoolean() || diff.path("too_large").asBoolean()) {
                    throw new IllegalStateException("GitLab diff 文件被折叠或超出大小限制");
                }
            }
            return diffs;
        }
        throw new IllegalStateException("找不到这次审查提交对应的 GitLab diff 版本");
    }

    private static boolean matchesVersion(JsonNode version, DiffRefs refs, boolean exact) {
        return refs.headSha().equals(version.path("head_commit_sha").asText()) && (!exact
                || (java.util.Objects.equals(refs.baseSha(), version.path("base_commit_sha").asText())
                    && java.util.Objects.equals(refs.startSha(), version.path("start_commit_sha").asText())));
    }

    @Override
    public long createOverviewDiscussion(long projectId, long mergeRequestIid, String body) {
        return createdNoteId(send("POST", mergeRequest(projectId, mergeRequestIid) + "/discussions",
                json.createObjectNode().put("body", body)));
    }

    @Override
    public long createLineDiscussion(long projectId, long mergeRequestIid, String path,
                                     Integer newLine, Integer oldLine, String headSha, String body) {
        DiffRefs refs = diffRefs(projectId, mergeRequestIid)
                .orElseThrow(() -> new IllegalStateException("合并请求 diff 尚未就绪，不能写入行评论"));
        if (!headSha.equals(refs.headSha())) {
            throw new DiffVersionChangedException();
        }
        return createLineDiscussion(projectId, mergeRequestIid, path, newLine, oldLine, refs, body);
    }

    @Override
    public long createLineDiscussion(long projectId, long mergeRequestIid, String path,
                                     Integer newLine, Integer oldLine, DiffRefs refs, String body) {
        String mergeRequest = mergeRequest(projectId, mergeRequestIid);
        VersionCheckFailedException.verify(this, projectId, mergeRequestIid, refs);
        String oldPath = path;
        String newPath = path;
        // 重命名时新旧路径不同，行评论需要同一版 diff 中的两侧路径才能定位。
        for (JsonNode diff : VersionCheckFailedException.read(
                () -> readDiffVersion(projectId, mergeRequestIid, refs, true))) {
            if (path.equals(diff.path("new_path").asText()) || path.equals(diff.path("old_path").asText())) {
                oldPath = diff.path("old_path").asText();
                newPath = diff.path("new_path").asText();
                break;
            }
        }
        ObjectNode payload = json.createObjectNode().put("body", body);
        ObjectNode position = payload.putObject("position");
        position.put("position_type", "text");
        position.put("base_sha", refs.baseSha());
        position.put("start_sha", refs.startSha());
        position.put("head_sha", refs.headSha());
        position.put("old_path", oldPath);
        position.put("new_path", newPath);
        if (newLine != null) { position.put("new_line", newLine); }
        if (oldLine != null) { position.put("old_line", oldLine); }
        try {
            return createdNoteId(send("POST", mergeRequest + "/discussions", payload));
        }
        catch (GitlabRequestException exception) {
            String error = exception.responseBody.toLowerCase(java.util.Locale.ROOT);
            // GitLab 拒绝行位置时把同一条评论发到概览；其余错误交给调用方处理。
            if ((exception.status == 400 || exception.status == 422)
                    && (error.contains("position") || error.contains("line_code")
                        || error.contains("new_line") || error.contains("old_line"))) {
                VersionCheckFailedException.verify(this, projectId, mergeRequestIid, refs);
                return createOverviewDiscussion(projectId, mergeRequestIid, body);
            }
            throw exception;
        }
    }

    @Override
    public void deleteNote(long projectId, long mergeRequestIid, long noteId) {
        String mr = mergeRequest(projectId, mergeRequestIid);
        try {
            send("DELETE", mr + "/notes/" + noteId, null);
        }
        catch (GitlabRequestException failure) {
            // 404 也可能隐藏权限不足；必须读完同一 MR 的评论并确认缺失，才能幂等清理本地索引。
            if (failure.status != 404 || !noteMissing(mr, noteId)) { throw failure; }
        }
    }

    private boolean noteMissing(String mr, long noteId) {
        var seen = new HashSet<Long>();
        for (JsonNode note : list(mr + "/notes")) {
            long id = checkedNoteId(note);
            if (!seen.add(id)) { throw new IllegalStateException("GitLab 评论清单包含重复编号"); }
        }
        return !seen.contains(noteId);
    }

    private static long checkedNoteId(JsonNode note) {
        JsonNode id = note.path("id");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() <= 0) {
            throw new IllegalStateException("GitLab 评论缺少有效编号");
        }
        return id.asLong();
    }

    @Override
    public List<String> listReplies(long projectId, long mergeRequestIid, long discussionId) {
        // 误报判定依据其他参与者的回复，排除原评论、系统事件和审查服务自己的发言。
        JsonNode discussion = discussion(projectId, mergeRequestIid, discussionId);
        long self = currentUserId();
        List<String> replies = new ArrayList<>();
        for (JsonNode note : discussion.path("notes")) {
            if (note.path("id").asLong() == discussionId || note.path("system").asBoolean()) { continue; }
            long authorId = note.path("author").path("id").asLong();
            if (authorId <= 0) { throw new IllegalStateException("GitLab 讨论回复缺少作者标识"); }
            if (authorId != self) {
                replies.add(note.path("body").asText());
            }
        }
        return List.copyOf(replies);
    }

    private synchronized long currentUserId() {
        if (currentUserId == null) {
            long id = get("/user").path("id").asLong();
            if (id <= 0) { throw new IllegalStateException("GitLab 未返回审查服务账号标识"); }
            currentUserId = id;
        }
        return currentUserId;
    }

    @Override
    public boolean isDiscussionResolved(long projectId, long mergeRequestIid, long discussionId) {
        return discussion(projectId, mergeRequestIid, discussionId)
                .path("notes").path(0).path("resolved").asBoolean();
    }

    @Override
    public void resolveDiscussion(long projectId, long mergeRequestIid, long discussionId) {
        resolveDiscussion(projectId, mergeRequestIid, discussionId, null);
    }

    @Override
    public void resolveDiscussion(long projectId, long mergeRequestIid, long discussionId, DiffRefs expected) {
        JsonNode discussion = discussion(projectId, mergeRequestIid, discussionId);
        if (expected != null) { expected.requireCurrent(diffRefs(projectId, mergeRequestIid)); }
        try {
            send("PUT", mergeRequest(projectId, mergeRequestIid) + "/discussions/"
                    + encode(discussion.path("id").asText()), json.createObjectNode().put("resolved", true));
        } catch (GitlabRequestException failure) {
            if (failure.status == 404) {
                // 定位成功后讨论仍可能被删除；重新读完清单才能把 404 当作已删除。
                discussion(projectId, mergeRequestIid, discussionId);
            }
            throw failure;
        }
    }

    @Override
    public List<String> listFiles(long projectId, String ref) {
        List<String> files = new ArrayList<>();
        for (JsonNode entry : list(project(projectId) + "/repository/tree?recursive=true&ref=" + encode(ref))) {
            if ("blob".equals(entry.path("type").asText())) { files.add(entry.path("path").asText()); }
        }
        return List.copyOf(files);
    }

    @Override
    public String readFile(long projectId, String path, String ref) {
        return request("GET", project(projectId) + "/repository/files/" + encode(path)
                + "/raw?ref=" + encode(ref), null).body();
    }

    @Override
    public String defaultBranch(long projectId) {
        String branch = get(project(projectId)).path("default_branch").asText();
        if (branch.isBlank()) { throw new IllegalStateException("被审查仓库没有默认分支"); }
        return branch;
    }

    @Override
    public String branchHead(long projectId, String branch) {
        String sha = get(project(projectId) + "/repository/branches/" + encode(branch)).path("commit").path("id").asText();
        if (sha.isBlank()) { throw new IllegalStateException("规范分支缺少提交标识"); }
        return sha;
    }

    private JsonNode discussion(long projectId, long mergeRequestIid, long noteId) {
        JsonNode found = null;
        var seen = new HashSet<Long>();
        for (JsonNode discussion : list(mergeRequest(projectId, mergeRequestIid) + "/discussions")) {
            JsonNode notes = discussion.path("notes");
            if (!discussion.path("id").isTextual() || discussion.path("id").asText().isBlank()
                    || !notes.isArray() || notes.isEmpty()) {
                throw new IllegalStateException("GitLab 讨论清单格式不正确");
            }
            for (JsonNode note : notes) {
                long id = checkedNoteId(note);
                if (!seen.add(id)) { throw new IllegalStateException("GitLab 讨论清单包含重复评论编号"); }
                if (id == noteId) { found = discussion; }
            }
        }
        if (found != null) { return found; }
        throw new DiscussionMissingException();
    }

    private long createdNoteId(JsonNode discussion) {
        long noteId = discussion.path("notes").path(0).path("id").asLong();
        if (noteId <= 0) { throw new IllegalStateException("GitLab 未返回已创建评论的编号"); }
        return noteId;
    }

    private String project(long projectId) {
        if (projectId <= 0 || (projectId != (boundProject == null ? properties.getProjectId() : boundProject)
                && !com.agent.codereviewagent.service.ReviewPolicy.gitlabMatches(projectId))) {
            throw new IllegalStateException("webhook 项目与配置的被审查仓库不一致");
        }
        return "/projects/" + projectId;
    }

    private String mergeRequest(long projectId, long mergeRequestIid) {
        return project(projectId) + "/merge_requests/" + mergeRequestIid;
    }

    private List<JsonNode> list(String path) {
        List<JsonNode> items = new ArrayList<>();
        int page = 1;
        while (true) {
            HttpResponse<String> response = request("GET", path + (path.contains("?") ? "&" : "?")
                    + "per_page=100&page=" + page, null);
            JsonNode batch = parse(response.body());
            if (!batch.isArray()) { throw new IllegalStateException("GitLab 列表响应格式不正确"); }
            batch.forEach(items::add);
            // 空的下一页页码表示末页；没有这个响应头时，满页才继续请求。
            Optional<String> nextHeader = response.headers().firstValue("X-Next-Page");
            if (nextHeader.isPresent()) {
                String next = nextHeader.get();
                if (next.isBlank()) { break; }
                try {
                    int nextPage = Integer.parseInt(next);
                    if (nextPage != page + 1) { throw new NumberFormatException(); }
                    page = nextPage;
                }
                catch (NumberFormatException exception) {
                    throw new IllegalStateException("GitLab 分页响应格式不正确");
                }
            }
            else if (batch.size() == 100) { page++; }
            else { break; }
        }
        return items;
    }

    private JsonNode get(String path) { return send("GET", path, null); }

    private JsonNode send(String method, String path, ObjectNode payload) {
        String body = request(method, path, payload).body();
        return body.isBlank() ? json.nullNode() : parse(body);
    }

    private JsonNode parse(String body) {
        try { return json.readTree(body); }
        catch (IOException exception) { throw new IllegalStateException("GitLab 响应不是有效 JSON", exception); }
    }

    private HttpResponse<String> request(String method, String path, ObjectNode payload) {
        if (properties.getBaseUrl().isBlank() || properties.getToken().isBlank()) {
            throw new IllegalStateException("GitLab base-url 或 token 尚未配置");
        }
        String base = properties.getBaseUrl().replaceAll("/+$", "");
        if (!base.endsWith("/api/v4")) { base += "/api/v4"; }
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(properties.getRequestTimeout())
                .header("PRIVATE-TOKEN", properties.getToken())
                .header("Content-Type", "application/json")
                .method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new GitlabRequestException(response.statusCode(), response.body());
            }
            return response;
        }
        catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("GitLab 请求被中断", exception);
        }
        catch (IOException exception) { throw new IllegalStateException("GitLab 连接失败", exception); }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override
    public boolean publicationRejected(RuntimeException failure) {
        return failure instanceof GitlabRequestException rejected
                && java.util.Set.of(400, 401, 403, 404, 422, 429).contains(rejected.status);
    }

    /** 响应正文只用于本适配器内判断位置拒绝，异常信息不暴露远端正文。 */
    private static final class GitlabRequestException extends IllegalStateException {
        private final int status;
        private final String responseBody;

        private GitlabRequestException(int status, String responseBody) {
            super("GitLab 接口请求失败，HTTP " + status);
            this.status = status;
            this.responseBody = responseBody;
        }
    }
}
