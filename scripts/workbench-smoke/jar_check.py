"""只启动生产 jar，检查资源/授权边界、旧 SQLite 升级（含密钥自动回填）、内网 GitLab Webhook 轮换和重启；仅使用本机双端口平台 fixture。"""
import argparse
from contextlib import closing, contextmanager
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import socket
import sqlite3
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from platform_fixture import ALPHA, BETA, EXAMPLES, GAMMA, serve_fixture

ROOT = Path(__file__).resolve().parents[2]
SECRET_PATTERN = re.compile(r"^[A-Za-z0-9_-]{43}$")


def request(url, token=None, method="GET", data=None, headers=None):
    headers = {"Accept": "*/*", **(headers or {})}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    if data is not None:
        data = json.dumps(data).encode()
        headers["Content-Type"] = "application/json"
    try:
        response = urlopen(Request(url, data=data, headers=headers, method=method), timeout=10)
    except HTTPError as error:
        response = error
    with response:
        return response.status, response.headers, response.read()


@contextmanager
def running(args, env, base, log):
    with log.open("w", encoding="utf-8") as stream:
        process = subprocess.Popen(args, cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                   creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        try:
            deadline = time.monotonic() + 90
            while process.poll() is None and time.monotonic() < deadline:
                try:
                    if request(base + "/")[0] == 200:
                        break
                except OSError:
                    pass
                time.sleep(.25)
            else:
                raise AssertionError("jar startup failed: " + log.read_text(encoding="utf-8", errors="replace")[-4000:])
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def seed(database, github_port=None, gitlab_port=None):
    with closing(sqlite3.connect(database)) as db:
        db.executescript("""
            CREATE TABLE review_record(id INTEGER PRIMARY KEY AUTOINCREMENT, project_id INTEGER NOT NULL,
                merge_request_iid INTEGER NOT NULL, outcome TEXT NOT NULL, reason TEXT, occurred_at TEXT NOT NULL);
            CREATE TABLE finding(id INTEGER PRIMARY KEY AUTOINCREMENT, project_id INTEGER NOT NULL,
                merge_request_iid INTEGER NOT NULL, discussion_id INTEGER NOT NULL, path TEXT, new_line INTEGER,
                old_line INTEGER, category TEXT, citation TEXT, comment_body TEXT NOT NULL, head_sha TEXT NOT NULL);
            INSERT INTO review_record VALUES(1001,9,3,'SUCCESS',NULL,'2026-10-15T09:00:00Z');
            INSERT INTO finding VALUES(2001,9,3,71,'main.go',7,NULL,'缺陷','错误处理','历史发现','old-head');
        """)
        if github_port is not None and gitlab_port is not None:
            db.executescript(f"""
                CREATE TABLE repository_profile(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    remote_id INTEGER NOT NULL,
                    full_name TEXT NOT NULL,
                    url TEXT NOT NULL UNIQUE,
                    standard_paths TEXT NOT NULL,
                    spec_paths TEXT NOT NULL,
                    UNIQUE(platform, remote_id)
                );
                INSERT INTO repository_profile(id, platform, remote_id, full_name, url, standard_paths, spec_paths)
                VALUES
                  (50, 'gitlab', 750, 'legacy/sub/order', 'http://127.0.0.1:{gitlab_port}/legacy/sub/order', 'CODING_STANDARD.md', ''),
                  (51, 'github', 851, 'legacy/portal', 'https://127.0.0.1:{github_port}/legacy/portal', '', '');
            """)


def wait_job(api, repo_id, expected_count=1):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        jobs = api(f"/api/repositories/{repo_id}/jobs")
        if len(jobs) >= expected_count and all(j["status"] in ("SUCCEEDED", "FAILED") for j in jobs[:expected_count]):
            return jobs
        time.sleep(.1)
    raise AssertionError(f"Timed out waiting for repository {repo_id} jobs: {api(f'/api/repositories/{repo_id}/jobs')}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / "target/code-review-agent-0.0.1-SNAPSHOT.jar")
    parser.add_argument("--artifacts", type=Path, default=ROOT / "target/jar-check")
    options = parser.parse_args()
    options.artifacts.mkdir(parents=True, exist_ok=True)
    assert options.jar.is_file(), "先执行 mvn -Pproduction clean package"
    token, secret = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if os.environ.get("JAVA_HOME") else "java"
    with tempfile.TemporaryDirectory(prefix="jar-check-") as temp, \
            serve_fixture() as (fixture, github_port, gitlab_port):
        assert github_port != gitlab_port
        database = Path(temp) / "legacy.db"
        seed(database, github_port, gitlab_port)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        base = f"http://127.0.0.1:{port}"
        gh_upstream = f"http://127.0.0.1:{github_port}"
        gl_upstream = f"http://127.0.0.1:{gitlab_port}"
        args = [java, "-jar", str(options.jar.resolve()), "--server.address=127.0.0.1", f"--server.port={port}",
                f"--spring.datasource.url=jdbc:sqlite:{database.as_posix()}", f"--review.github.base-url={gh_upstream}",
                "--review.github.token=fixture-only", f"--review.github.webhook-secret={secret}",
                f"--review.gitlab.webhook-secret={secret}", f"--review.gitlab.base-url={gl_upstream}",
                "--review.gitlab.token=fixture-only",
                f"--spring.ai.openai.base-url={gh_upstream}", f"--spring.ai.openai.chat.base-url={gh_upstream}",
                "--spring.ai.openai.api-key=fixture-only", "--spring.ai.openai.chat.api-key=fixture-only",
                "--spring.ai.openai.chat.options.model=smoke", "--spring.ai.retry.max-attempts=1"]

        def api(path, method="GET", data=None):
            code, _, body = request(base + path, token, method, data)
            assert code in (200, 202), (path, code, body)
            return json.loads(body)["data"]

        with running(args + ["--review.workbench.token="], os.environ.copy(), base, options.artifacts / "unconfigured.log"):
            assert request(base + "/api/repositories")[0] == 503
        with running(args + [f"--review.workbench.token={token}"], os.environ.copy(), base, options.artifacts / "first.log"):
            index = request(base + "/")[2]
            assert b"<html" in index.lower()
            for path in ("/index.html", "/repositories", "/repositories/", "/reviews", "/reviews/"):
                code, headers, body = request(base + path)
                assert code == 200 and body == index and "text/html" in headers["Content-Type"], path
            assets = re.findall(r'(?:src|href)="(/[^\"]+)"', index.decode())
            assert any(path.endswith(".js") for path in assets), assets
            for path in assets:
                code, _, body = request(base + path)
                assert code == 200 and body != index, path
            for path in ("/api/unknown", "/assets/missing.js", "/missing.css", "/unknown",
                         "/repositories/missing.js", "/github/webhooks/missing", "/gitlab/webhooks/missing"):
                code, _, body = request(base + path, token)
                assert code == 404 and body != index, (path, code)
            for credential in (None, "wrong"):
                code, headers, _ = request(base + "/api/repositories", credential)
                assert code == 401 and headers["Cache-Control"] == "no-store"
            for path in ("/github/webhooks/pull-requests", "/gitlab/webhooks/merge-requests"):
                assert request(base + path, method="POST", data={})[0] == 403
            assert request(base + "/reviews", method="POST")[0] == 405

            # 验证旧 SQLite 升级：已有 GitLab 仓库回填 43 位独立密钥，GitHub 保持 NULL，review_prompt 默认 ""。
            legacy_gl = api("/api/repositories/50")
            legacy_gh = api("/api/repositories/51")
            legacy_gl_secret = legacy_gl["webhookSecret"]
            assert legacy_gl["reviewPrompt"] == "" and legacy_gl["webhookPath"] == "/gitlab/webhooks/merge-requests"
            assert SECRET_PATTERN.fullmatch(legacy_gl_secret or ""), legacy_gl
            assert legacy_gh["reviewPrompt"] == "" and legacy_gh["webhookPath"] is None and legacy_gh["webhookSecret"] is None
            with closing(sqlite3.connect(database)) as db:
                assert db.execute("SELECT review_prompt, webhook_secret FROM repository_profile WHERE id=50").fetchone() == ("", legacy_gl_secret)
                assert db.execute("SELECT review_prompt, webhook_secret FROM repository_profile WHERE id=51").fetchone() == ("", None)

            ids = {}
            fixture.finish_alpha.set()
            for example, status in ((ALPHA, "SUCCEEDED"), (BETA, "FAILED")):
                profile = api("/api/repositories", "POST", {"url": f"https://127.0.0.1:{github_port}/{example.full_name}",
                              "standardPaths": [example.standard], "specPaths": [example.spec]})
                ids[example.name] = profile["id"]
                assert profile["reviewPrompt"] == "" and profile["webhookSecret"] is None and profile["webhookPath"] is None
                path = f"/api/repositories/{profile['id']}"
                api(path + "/skills/review", "PUT", {"content": example.skill, "enabled": True})
                job = api(path + "/jobs", "POST", {"number": example.number})
                jobs = wait_job(api, profile["id"], 1)
                assert len(jobs) == 1 and jobs[0]["status"] == status, jobs
                assert api(path + "/jobs", "POST", {"number": example.number})["id"] == job["id"]

            # 登记内网 HTTP 多级子组 GitLab 仓库，校验 reviewPrompt 边界与独立密钥轮换。
            gamma_url = f"http://127.0.0.1:{gitlab_port}/{GAMMA.full_name}"
            gamma = api("/api/repositories", "POST", {
                "url": gamma_url,
                "standardPaths": [],
                "specPaths": [],
                "reviewPrompt": f"  \r\n{GAMMA.review_prompt}  \n",
            })
            ids[GAMMA.name] = gamma["id"]
            gamma_initial_secret = gamma["webhookSecret"]
            assert gamma["platform"] == "gitlab" and gamma["url"] == gamma_url
            assert gamma["reviewPrompt"] == GAMMA.review_prompt
            assert gamma["webhookPath"] == "/gitlab/webhooks/merge-requests"
            assert SECRET_PATTERN.fullmatch(gamma_initial_secret or ""), gamma

            # 非法 reviewPrompt（空字符 / > 64 KiB）及对 GitHub 仓库轮换密钥均返回 400。
            for bad_prompt in ("含空字符\u0000规则", "规" * 21846):
                code, _, _ = request(f"{base}/api/repositories/{gamma['id']}", token, "PUT", {
                    "url": gamma_url, "standardPaths": [], "specPaths": [], "reviewPrompt": bad_prompt,
                })
                assert code == 400
            assert request(f"{base}/api/repositories/{ids[ALPHA.name]}/webhook-secret", token, "POST")[0] == 400
            assert request(f"{base}/api/repositories/999999/webhook-secret", token, "POST")[0] == 404

            rotated = api(f"/api/repositories/{gamma['id']}/webhook-secret", "POST")
            gamma_rotated_secret = rotated["webhookSecret"]
            assert SECRET_PATTERN.fullmatch(gamma_rotated_secret or "") and gamma_rotated_secret != gamma_initial_secret
            assert rotated["reviewPrompt"] == GAMMA.review_prompt

            mr_payload = {
                "object_kind": "merge_request",
                "project": {"id": GAMMA.repository_id},
                "object_attributes": {"action": "open", "iid": 61, "last_commit": {"id": GAMMA.mr_heads[61]}},
            }
            for bad_token in (gamma_initial_secret, secret):
                assert request(base + "/gitlab/webhooks/merge-requests", method="POST", data=mr_payload,
                               headers={"X-Gitlab-Event": "Merge Request Hook", "X-Gitlab-Token": bad_token})[0] == 403
            assert request(base + "/gitlab/webhooks/merge-requests", method="POST", data=mr_payload,
                           headers={"X-Gitlab-Event": "Merge Request Hook", "X-Gitlab-Token": gamma_rotated_secret})[0] == 202
            gamma_jobs = wait_job(api, gamma["id"], 1)
            assert len(gamma_jobs) == 1 and gamma_jobs[0]["status"] == "SUCCEEDED" and gamma_jobs[0]["source"] == "webhook"
            gamma_detail = api(f"/api/repositories/{gamma['id']}/jobs/{gamma_jobs[0]['id']}")
            expected_mr_url = f"{gamma_url}/-/merge_requests/61"
            assert gamma_detail["changeUrl"] == expected_mr_url, gamma_detail
            assert gamma_detail["result"]["availability"] == "RECORDED" and gamma_detail["result"]["publishedCount"] == 1
            assert len(gamma_detail["result"]["findings"]) == 1
            disc_url = gamma_detail["result"]["findings"][0]["discussionUrl"]
            assert disc_url and disc_url.startswith(expected_mr_url + "#note_"), gamma_detail

            fixture.verify_inputs(expected_gitlab_mrs=(61,))
            payload = {"action": "opened", "number": ALPHA.number,
                       "repository": {"id": ALPHA.repository_id, "full_name": ALPHA.full_name},
                       "pull_request": {"head": {"sha": ALPHA.head_ref}}}
            signature = hmac.new(secret.encode(), json.dumps(payload).encode(), hashlib.sha256).hexdigest()
            assert request(base + "/github/webhooks/pull-requests", method="POST", data=payload,
                           headers={"X-GitHub-Event": "pull_request", "X-Hub-Signature-256": "sha256=" + signature})[0] == 202
            assert len(api(f"/api/repositories/{ids[ALPHA.name]}/jobs")) == 1
        with closing(sqlite3.connect(database)) as db:
            for state in ("QUEUED", "RUNNING"):
                db.execute("INSERT INTO workbench_job(repository_id,change_number,head_sha,base_sha,start_sha,status,source,created_at) "
                           "VALUES(?,99,?,'b','s',?,'manual','2026-10-15T09:00:00Z')", (ids[ALPHA.name], state, state))
            db.commit()
        with running(args + [f"--review.workbench.token={token}"], os.environ.copy(), base, options.artifacts / "restart.log"):
            assert len(api("/api/repositories")) == 5
            assert api("/api/repositories/50")["webhookSecret"] == legacy_gl_secret
            assert api("/api/repositories/51")["webhookSecret"] is None
            gamma_after = api(f"/api/repositories/{ids[GAMMA.name]}")
            assert gamma_after["reviewPrompt"] == GAMMA.review_prompt
            assert gamma_after["webhookSecret"] == gamma_rotated_secret
            for example in EXAMPLES:
                path = f"/api/repositories/{ids[example.name]}"
                assert api(path)["standardPaths"] == [example.standard]
                assert api(path + "/skills/review")["content"] == example.skill
            assert [j["status"] for j in api(f"/api/repositories/{ids[ALPHA.name]}/jobs")] == ["FAILED", "FAILED", "SUCCEEDED"]
            assert [j["status"] for j in api(f"/api/repositories/{ids[BETA.name]}/jobs")] == ["FAILED"]
            assert [j["status"] for j in api(f"/api/repositories/{ids[GAMMA.name]}/jobs")] == ["SUCCEEDED"]
            with closing(sqlite3.connect(database)) as db:
                assert db.execute("SELECT outcome,occurred_at FROM review_record WHERE id=1001").fetchone() == ("SUCCESS", "2026-10-15T09:00:00Z")
                assert db.execute("SELECT comment_body FROM finding WHERE id=2001").fetchone()[0] == "历史发现"
                assert "failure_detail" in {r[1] for r in db.execute("PRAGMA table_info(review_record)")}
                repo_cols = {r[1] for r in db.execute("PRAGMA table_info(repository_profile)")}
                assert {"review_prompt", "webhook_secret"}.issubset(repo_cols), repo_cols
    summary = ("PASS: production jar pages/assets, 401/503/404/405, legacy SQLite secret backfill, "
               "reviewPrompt validation & injection, GitLab webhook secret rotation (403/202), "
               "retry/dedup, and restart persistence. Local dual-port fixture only; no browser acceptance.")
    (options.artifacts / "result.txt").write_text(summary + "\n", encoding="utf-8")
    print(summary)


if __name__ == "__main__":
    main()
