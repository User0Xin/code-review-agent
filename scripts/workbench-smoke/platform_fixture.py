"""只在 loopback 上提供合成 GitHub / 内网 GitLab / OpenAI 响应；记录模型实际收到的输入与平台写回。"""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import threading
from urllib.parse import parse_qs, unquote, urlsplit

ROOT = Path(__file__).resolve().parents[2]
BUILTIN_REVIEW_SKILL = (ROOT / "src/main/resources/skills/review/SKILL.md").read_text(encoding="utf-8")


class Example:
    def __init__(self, name, number, repository_id, digit):
        self.name, self.number, self.repository_id = name, number, repository_id
        self.full_name = f"smoke/{name}"
        self.standard = f"rules/{name}.md"
        self.spec = f"docs/{name}.md"
        self.rule_text = f"{name}: standard at rules branch"
        self.spec_text = f"{name}: spec at pull request head"
        self.skill = f"---\nname: review-{name}\ndescription: Local smoke fixture\n---\n\n# Review skill for {name}\n"
        self.rules_ref = digit * 40
        self.head_ref = ("a" if name == "alpha" else "b") * 40


class GitlabExample:
    def __init__(self):
        self.name = "gamma"
        self.repository_id = 721
        self.full_name = "group/subgroup/service-order"
        self.standard = "CODING_STANDARD.md"
        self.spec = "docs/order-spec.md"
        self.rule_text = "gamma: intranet gitlab coding standard"
        self.spec_text = "gamma: intranet gitlab order spec"
        self.initial_prompt = "1. 禁止在循环内调用数据库\n2. 初始草稿规则"
        self.review_prompt = "1. 禁止在循环内调用数据库或远程 RPC\n2. 金额计算必须使用 BigDecimal"
        self.rules_ref = "3" * 40
        self.mr_heads = {
            61: "c" * 40,  # open
            62: "d" * 40,  # reopen
            63: "e" * 40,  # update with oldrev
            64: "f" * 40,  # post-restart open
        }


ALPHA = Example("alpha", 41, 101, "1")
BETA = Example("beta", 52, 102, "2")
EXAMPLES = (ALPHA, BETA)
GAMMA = GitlabExample()


class Fixture:
    def __init__(self):
        self._lock = threading.Lock()
        self.model_inputs = {}
        self.gitlab_reviews = {}
        self.picker_calls = []
        self.notes = []
        self.gitlab_discussions = []
        self.unexpected = []
        self.model_entered = threading.Event()
        self.finish_alpha = threading.Event()

    def github_or_model_response(self, method, target, body):
        uri = urlsplit(target)
        path = unquote(uri.path)
        if method == "POST" and path == "/v1/chat/completions":
            messages = {m["role"]: m["content"] for m in body["messages"]}
            request = json.loads(messages["user"])
            task = request["task"]
            payload = request["input"]
            if task == "select_coding_standards":
                with self._lock:
                    self.picker_calls.append((task, messages["system"], payload))
                selected = [p for p in payload["candidates"] if p == GAMMA.standard]
                return 200, _chat_completion(json.dumps({"paths": selected}))
            if task == "select_spec_documents":
                with self._lock:
                    self.picker_calls.append((task, messages["system"], payload))
                selected = [p for p in payload["candidates"] if p == GAMMA.spec]
                return 200, _chat_completion(json.dumps({"paths": selected}))
            if task != "review":
                raise ValueError(f"Unexpected model task: {task}")
            if payload["headSha"] in GAMMA.mr_heads.values():
                iid = payload["mergeRequestIid"]
                with self._lock:
                    self.gitlab_reviews[iid] = (messages["system"], payload)
                answer = json.dumps({
                    "drafts": [{
                        "path": "OrderService.java",
                        "newLine": 12,
                        "oldLine": None,
                        "category": "缺陷",
                        "citation": "仓库审查规则：禁止在循环内调用数据库或远程 RPC",
                        "commentBody": f"MR !{iid} 循环内调用数据库违反仓库审查规则，请改为批量查询。",
                        "priorDiscussionId": None,
                    }],
                    "resolvedDiscussionIds": [],
                    "declinedDiscussionIds": [],
                }, ensure_ascii=False)
                return 200, _chat_completion(answer)
            example = next(x for x in EXAMPLES if payload["headSha"] == x.head_ref)
            with self._lock:
                self.model_inputs[example.name] = (messages["system"], payload)
            if example is ALPHA:
                self.model_entered.set()
                if not self.finish_alpha.wait(timeout=25):
                    raise TimeoutError("Browser did not observe the active job")
                answer = json.dumps({"drafts": [], "resolvedDiscussionIds": []})
            else:
                # Valid transport but invalid review JSON exercises the service's normal failure path.
                answer = "fixture deliberately returned invalid JSON"
            return 200, _chat_completion(answer)
        for x in EXAMPLES:
            prefix = f"/repos/{x.full_name}"
            if not (path == prefix or path.startswith(prefix + "/")):
                continue
            route = path[len(prefix):]
            if method == "GET":
                if not route:
                    return 200, {"id": x.repository_id, "full_name": x.full_name, "default_branch": "main"}
                if route == f"/pulls/{x.number}":
                    return 200, {"head": {"sha": x.head_ref}, "base": {"sha": x.rules_ref},
                                 "body": f"{x.name} change", "changed_files": 1}
                if route == f"/pulls/{x.number}/files":
                    return 200, [{"filename": "demo.txt", "status": "modified",
                                  "patch": "@@ -1 +1 @@\n-before\n+after", "additions": 1, "deletions": 1}]
                if route == "/commits/main":
                    return 200, {"sha": x.rules_ref}
                if route in (f"/git/trees/{x.head_ref}", f"/git/trees/{x.rules_ref}"):
                    return 200, {"truncated": False, "tree": [
                        {"type": "blob", "path": f} for f in (x.standard, x.spec, "docs/unused.md")]}
                if route.startswith("/contents/"):
                    key = (route.removeprefix("/contents/"), parse_qs(uri.query).get("ref", [""])[0])
                    allowed = {(x.standard, x.rules_ref): x.rule_text, (x.spec, x.head_ref): x.spec_text}
                    if key in allowed:
                        return 200, allowed[key]
            if method == "POST" and route == f"/issues/{x.number}/comments":
                with self._lock:
                    self.notes.append((x.name, body["body"]))
                    note_id = 10 + len(self.notes)
                return 201, {"id": note_id}
        raise ValueError(f"Unexpected GitHub/OpenAI fixture request: {method} {path}")

    def gitlab_response(self, method, target, headers, body):
        if headers.get("PRIVATE-TOKEN") != "fixture-only":
            return 403, {"message": "403 Forbidden"}
        uri = urlsplit(target)
        raw_path = uri.path
        query = parse_qs(uri.query)
        project_root = f"/api/v4/projects/{GAMMA.repository_id}"
        encoded_name = GAMMA.full_name.replace("/", "%2F")
        if method == "GET":
            if raw_path in (f"/api/v4/projects/{encoded_name}", project_root):
                return 200, {
                    "id": GAMMA.repository_id,
                    "path_with_namespace": GAMMA.full_name,
                    "default_branch": "main",
                }
            if raw_path == f"{project_root}/repository/branches/main":
                return 200, {"commit": {"id": GAMMA.rules_ref}}
            if raw_path == f"{project_root}/repository/tree":
                ref = query.get("ref", [""])[0]
                if ref == GAMMA.rules_ref or ref in GAMMA.mr_heads.values():
                    return 200, [
                        {"type": "blob", "path": GAMMA.standard},
                        {"type": "blob", "path": GAMMA.spec},
                        {"type": "blob", "path": "OrderService.java"},
                    ]
            file_match = re.fullmatch(rf"{re.escape(project_root)}/repository/files/([^/]+)/raw", raw_path)
            if file_match:
                file_path = unquote(file_match.group(1))
                ref = query.get("ref", [""])[0]
                if file_path == GAMMA.standard and ref == GAMMA.rules_ref:
                    return 200, GAMMA.rule_text
                if file_path == GAMMA.spec and ref in GAMMA.mr_heads.values():
                    return 200, GAMMA.spec_text
            mr_match = re.fullmatch(rf"{re.escape(project_root)}/merge_requests/(\d+)(?:/(versions)(?:/(\d+))?)?", raw_path)
            if mr_match:
                iid = int(mr_match.group(1))
                sub = mr_match.group(2)
                vid = int(mr_match.group(3)) if mr_match.group(3) else None
                if iid in GAMMA.mr_heads:
                    head = GAMMA.mr_heads[iid]
                    version_id = 600 + iid
                    if sub is None:
                        return 200, {
                            "iid": iid,
                            "description": f"gamma mr {iid}",
                            "diff_refs": {
                                "head_sha": head,
                                "base_sha": GAMMA.rules_ref,
                                "start_sha": GAMMA.rules_ref,
                            },
                        }
                    if sub == "versions" and vid is None:
                        return 200, [{
                            "id": version_id,
                            "head_commit_sha": head,
                            "base_commit_sha": GAMMA.rules_ref,
                            "start_commit_sha": GAMMA.rules_ref,
                        }]
                    if sub == "versions" and vid == version_id:
                        return 200, {
                            "id": version_id,
                            "head_commit_sha": head,
                            "base_commit_sha": GAMMA.rules_ref,
                            "start_commit_sha": GAMMA.rules_ref,
                            "real_size": "1",
                            "state": "collected",
                            "diffs": [{
                                "old_path": "OrderService.java",
                                "new_path": "OrderService.java",
                                "diff": "@@ -10,2 +10,4 @@\n+for (var id : ids) {\n+    repo.findById(id);\n+}",
                            }],
                        }
        if method == "POST":
            disc_match = re.fullmatch(rf"{re.escape(project_root)}/merge_requests/(\d+)/discussions", raw_path)
            if disc_match:
                iid = int(disc_match.group(1))
                if iid in GAMMA.mr_heads:
                    with self._lock:
                        self.gitlab_discussions.append((iid, body["body"], body.get("position")))
                        note_id = 500 + len(self.gitlab_discussions)
                    return 201, {
                        "id": f"disc-{note_id}",
                        "notes": [{"id": note_id, "body": body["body"], "resolved": False}],
                    }
        raise ValueError(f"Unexpected GitLab fixture request: {method} {raw_path}")

    def verify_inputs(self, expected_gitlab_mrs=(), expected_gitlab_prompt=GAMMA.review_prompt):
        assert set(self.model_inputs) == {x.name for x in EXAMPLES}, self.model_inputs.keys()
        for x in EXAMPLES:
            system, payload = self.model_inputs[x.name]
            assert system == x.skill, f"{x.name}: wrong effective skill or leaked reviewPrompt"
            assert GAMMA.review_prompt not in system and "<repository_review_rules>" not in system
            assert payload["codingStandards"]["documents"] == [{"path": x.standard, "content": x.rule_text}]
            assert payload["spec"]["documents"] == [{"path": x.spec, "content": x.spec_text}]
            assert payload["headSha"] == x.head_ref and payload["mergeRequestIid"] == x.number
        if expected_gitlab_mrs:
            expected_set = set(expected_gitlab_mrs)
            assert set(self.gitlab_reviews) == expected_set, (self.gitlab_reviews.keys(), expected_set)
            # select_coding_standards / select_spec_documents 不得混入仓库审查规则 Prompt
            picker_tasks = {task for task, _, _ in self.picker_calls}
            assert picker_tasks == {"select_coding_standards", "select_spec_documents"}, picker_tasks
            for task, system, _ in self.picker_calls:
                assert system == BUILTIN_REVIEW_SKILL, f"{task}: picker SystemMessage was polluted"
                assert expected_gitlab_prompt not in system and "<repository_review_rules>" not in system
            for iid in expected_gitlab_mrs:
                system, payload = self.gitlab_reviews[iid]
                assert system.startswith(BUILTIN_REVIEW_SKILL), f"MR !{iid}: missing base review skill"
                assert expected_gitlab_prompt in system, f"MR !{iid}: missing repository reviewPrompt"
                assert "<repository_review_rules>" in system and "优先于内置「通用坏味道」" in system
                assert system.count("<repository_review_rules>") == 1 and system.count("</repository_review_rules>") == 1
                guardrail = '严格只输出单一 JSON 对象 `{"drafts":[...],"resolvedDiscussionIds":[...],"declinedDiscussionIds":[...]}`'
                assert guardrail in system, f"MR !{iid}: missing JSON contract guardrail"
                assert system.index("<repository_review_rules>") < system.index(expected_gitlab_prompt) < system.index("</repository_review_rules>") < system.index(guardrail)
                assert ALPHA.skill not in system and BETA.skill not in system
                assert payload["codingStandards"]["documents"] == [{"path": GAMMA.standard, "content": GAMMA.rule_text}]
                assert payload["spec"]["documents"] == [{"path": GAMMA.spec, "content": GAMMA.spec_text}]
                assert payload["headSha"] == GAMMA.mr_heads[iid] and payload["mergeRequestIid"] == iid
            posted_mrs = [iid for iid, text, pos in self.gitlab_discussions
                          if f"MR !{iid}" in text and pos and pos.get("new_path") == "OrderService.java"]
            assert posted_mrs == list(expected_gitlab_mrs), self.gitlab_discussions
        assert not self.unexpected, self.unexpected
        assert [name for name, _ in self.notes] == ["beta"], "The failed review should write one local failure note"


def _chat_completion(content):
    return {
        "id": "smoke",
        "object": "chat.completion",
        "created": 1,
        "model": "smoke",
        "choices": [{
            "index": 0,
            "finish_reason": "stop",
            "message": {"role": "assistant", "content": content},
        }],
    }


def _make_handler(fixture, responder):
    class Handler(BaseHTTPRequestHandler):
        def dispatch(self):
            try:
                length = int(self.headers.get("Content-Length", 0))
                body = json.loads(self.rfile.read(length)) if length else None
                status, response = responder(self.command, self.path, self.headers, body)
            except Exception as error:
                with fixture._lock:
                    fixture.unexpected.append(str(error))
                status, response = 404, {"error": "Unknown local fixture request"}
            raw = isinstance(response, str)
            data = (response if raw else json.dumps(response)).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", ("text/plain" if raw else "application/json") + "; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        do_GET = do_POST = dispatch

        def log_message(self, *_):
            pass

    return Handler


@contextmanager
def serve_fixture():
    fixture = Fixture()
    gh_handler = _make_handler(
        fixture,
        lambda method, path, _headers, body: fixture.github_or_model_response(method, path, body),
    )
    gl_handler = _make_handler(fixture, fixture.gitlab_response)
    with ThreadingHTTPServer(("127.0.0.1", 0), gh_handler) as gh_server, \
            ThreadingHTTPServer(("127.0.0.1", 0), gl_handler) as gl_server:
        assert gh_server.server_port != gl_server.server_port
        gh_thread = threading.Thread(target=gh_server.serve_forever, daemon=True)
        gl_thread = threading.Thread(target=gl_server.serve_forever, daemon=True)
        gh_thread.start()
        gl_thread.start()
        try:
            yield fixture, gh_server.server_port, gl_server.server_port
        finally:
            fixture.finish_alpha.set()
            gh_server.shutdown()
            gl_server.shutdown()
            gh_thread.join()
            gl_thread.join()
