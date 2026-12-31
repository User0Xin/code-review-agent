"""运行单个生产 jar + Playwright 验收；不访问真实 GitHub、GitLab 或模型服务。"""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen

from playwright.sync_api import expect, sync_playwright
from platform_fixture import ALPHA, BETA, EXAMPLES, GAMMA, serve_fixture

ROOT = Path(__file__).resolve().parents[2]
SECRET_PATTERN = re.compile(r"^[A-Za-z0-9_-]{43}$")
GLOBAL_GITLAB_FALLBACK_SECRET = "global-fallback-only"


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def fetch(url, token):
    req = Request(url, headers={"Authorization": f"Bearer {token}"})
    with urlopen(req, timeout=5) as response:
        return response.read()


def post_gitlab_webhook(api, secret_token, iid, action, head_sha, oldrev=None):
    attributes = {"action": action, "iid": iid, "last_commit": {"id": head_sha}}
    if oldrev is not None:
        attributes["oldrev"] = oldrev
    payload = json.dumps({
        "object_kind": "merge_request",
        "project": {"id": GAMMA.repository_id},
        "object_attributes": attributes,
    }).encode("utf-8")
    headers = {"Content-Type": "application/json", "X-Gitlab-Event": "Merge Request Hook"}
    if secret_token is not None:
        headers["X-Gitlab-Token"] = secret_token
    try:
        response = urlopen(Request(api + "/gitlab/webhooks/merge-requests", data=payload, headers=headers, method="POST"), timeout=10)
    except HTTPError as error:
        response = error
    with response:
        return response.status, response.read()


@contextmanager
def service(command, cwd, env, check_url, token, log):
    with log.open("w", encoding="utf-8") as stream:
        process = subprocess.Popen(command, cwd=cwd, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                   creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        try:
            deadline = time.monotonic() + 90
            while time.monotonic() < deadline and process.poll() is None:
                try:
                    fetch(check_url, token)
                    break
                except OSError:
                    time.sleep(.25)
            else:
                last = log.read_text(encoding="utf-8", errors="replace").splitlines()[-15:]
                raise RuntimeError(f"Local service did not start: {check_url}\n" + "\n".join(last))
            yield
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def mutation(page, method, path, action):
    with page.expect_response(lambda r: urlsplit(r.url).path == path and r.request.method == method) as event:
        action()
    response = event.value
    if not response.ok:
        raise AssertionError(f"{method} {path}: HTTP {response.status}: {response.text()[:250]}")
    return response.json()["data"]


def check_layout(page, width, height, name, artifacts):
    page.set_viewport_size({"width": width, "height": height})
    expect(page.get_by_test_id("repo-select")).to_be_visible()
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth + 1"), f"{name}: horizontal overflow"
    if artifacts:
        page.screenshot(path=str(artifacts / (name + ".png")), full_page=True)


def run_browser(options, fixture, github_port, gitlab_port, ui, api, token):
    failures = []
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True, executable_path=options.browser)
        try:
            context = browser.new_context(
                viewport={"width": 1440, "height": 900},
                permissions=["clipboard-read", "clipboard-write"],
            )
            page = context.new_page()
            page.set_default_timeout(12000)
            page.on("pageerror", lambda err: failures.append(str(err)))
            page.goto(ui + "/repositories", wait_until="networkidle")
            el = page.get_by_test_id
            el("workbench-token").fill(token)
            el("workbench-unlock").click()

            # 1. 登记两个 GitHub 仓库，确认 GitHub 仓库不渲染 gitlab-webhook-panel。
            ids = {}
            for x in EXAMPLES:
                if ids:
                    el("repo-new").click()
                    expect(page.get_by_role("dialog", name="添加被审查仓库")).to_be_visible()
                    page.keyboard.press("Escape")
                    expect(el("repo-select")).to_have_value(str(ids[ALPHA.name]))
                    el("repo-new").click()
                el("repo-url").fill(f"https://127.0.0.1:{github_port}/{x.full_name}")
                el("repo-standards").fill(x.standard)
                el("repo-specs").fill(x.spec)
                saved = mutation(page, "POST", "/api/repositories", el("repo-save").click)
                ids[x.name] = saved["id"]
                el("repo-select").select_option(str(saved["id"]))
                assert saved["standardPaths"] == [x.standard] and saved["specPaths"] == [x.spec]
                assert saved["reviewPrompt"] == "" and saved["webhookSecret"] is None
                expect(el("gitlab-webhook-panel")).to_have_count(0)
                mutation(page, "PUT", f"/api/repositories/{saved['id']}/skills/review",
                         lambda: el("skill-file-review").set_input_files(
                             {"name": "SKILL.md", "mimeType": "text/markdown", "buffer": x.skill.encode()}))

            # 2. 在工作台登记内网 HTTP 多级子组 GitLab 仓库并填写、修改多行审查规则 Prompt。
            gamma_url = f"http://127.0.0.1:{gitlab_port}/{GAMMA.full_name}"
            el("repo-new").click()
            dialog = page.get_by_role("dialog", name="添加被审查仓库")
            expect(dialog).to_be_visible()
            dialog.get_by_test_id("repo-url").fill(gamma_url)
            dialog.get_by_test_id("repo-review-prompt").fill(GAMMA.initial_prompt)
            created_gamma = mutation(page, "POST", "/api/repositories", dialog.get_by_test_id("repo-save").click)
            ids[GAMMA.name] = created_gamma["id"]
            initial_secret = created_gamma["webhookSecret"]
            assert created_gamma["platform"] == "gitlab" and created_gamma["remoteId"] == GAMMA.repository_id
            assert created_gamma["fullName"] == GAMMA.full_name and created_gamma["url"] == gamma_url
            assert created_gamma["reviewPrompt"] == GAMMA.initial_prompt
            assert created_gamma["webhookPath"] == "/gitlab/webhooks/merge-requests"
            assert SECRET_PATTERN.fullmatch(initial_secret or ""), created_gamma

            expect(el("repo-select")).to_have_value(str(ids[GAMMA.name]))
            expect(el("repo-review-prompt")).to_have_value(GAMMA.initial_prompt)
            el("repo-review-prompt").fill(GAMMA.review_prompt)
            updated_gamma = mutation(page, "PUT", f"/api/repositories/{ids[GAMMA.name]}", el("repo-save").click)
            assert updated_gamma["reviewPrompt"] == GAMMA.review_prompt
            assert updated_gamma["webhookSecret"] == initial_secret

            # 3. 核对 GitLab Webhook 卡片：URL、默认掩码 43 位密钥、键盘显隐切换、一键复制（含非 HTTPS 回退）、取消与确认轮换。
            panel = el("gitlab-webhook-panel")
            expect(panel).to_be_visible()
            expected_hook_url = f"{ui}/gitlab/webhooks/merge-requests"
            expect(el("gitlab-webhook-url")).to_have_value(expected_hook_url)
            expect(el("gitlab-webhook-secret")).to_have_attribute("type", "password")
            expect(el("gitlab-webhook-secret")).to_have_value(initial_secret)
            expect(el("gitlab-webhook-secret-toggle")).to_have_text("显示密钥")

            # 一键复制 Webhook URL（标准 Clipboard API）
            el("gitlab-webhook-url-copy").click()
            expect(panel.get_by_role("status")).to_have_text("Webhook URL 已复制。")
            assert page.evaluate("() => navigator.clipboard.readText()") == expected_hook_url

            # 模拟内网 HTTP 非安全上下文 navigator.clipboard.writeText 拒绝，验证隐藏态复制真实密钥与 execCommand 回退
            page.evaluate("""() => {
                const rawClipboard = navigator.clipboard;
                const readText = rawClipboard.readText.bind(rawClipboard);
                Object.defineProperty(navigator, 'clipboard', {
                    configurable: true,
                    value: {
                        readText,
                        writeText: () => Promise.reject(new DOMException('Insecure HTTP context', 'NotAllowedError')),
                    },
                });
            }""")
            el("gitlab-webhook-secret-copy").click()
            expect(panel.get_by_role("status")).to_have_text("Secret Token 已复制。")
            assert page.evaluate("() => navigator.clipboard.readText()") == initial_secret

            # 键盘可达与焦点切换：Enter 显隐密钥 -> Tab 到复制 -> Tab 到重新生成 -> Enter 打开二次确认条 -> 取消
            el("gitlab-webhook-secret-toggle").focus()
            assert page.evaluate("() => document.activeElement?.getAttribute('data-testid')") == "gitlab-webhook-secret-toggle"
            page.keyboard.press("Enter")
            expect(el("gitlab-webhook-secret")).to_have_attribute("type", "text")
            expect(el("gitlab-webhook-secret-toggle")).to_have_text("隐藏密钥")
            page.keyboard.press("Tab")
            assert page.evaluate("() => document.activeElement?.getAttribute('data-testid')") == "gitlab-webhook-secret-copy"
            page.keyboard.press("Tab")
            assert page.evaluate("() => document.activeElement?.getAttribute('data-testid')") == "gitlab-webhook-secret-rotate"
            page.keyboard.press("Enter")
            expect(el("gitlab-webhook-rotate-confirm-strip")).to_be_visible()
            el("gitlab-webhook-secret-rotate-cancel").click()
            expect(el("gitlab-webhook-rotate-confirm-strip")).to_have_count(0)

            # 切换到 GitHub 仓库隐藏面板，切回 GitLab 仓库时重置为默认掩码隐藏态
            el("repo-select").select_option(str(ids[ALPHA.name]))
            expect(el("gitlab-webhook-panel")).to_have_count(0)
            el("repo-select").select_option(str(ids[GAMMA.name]))
            expect(el("gitlab-webhook-panel")).to_be_visible()
            expect(el("gitlab-webhook-secret")).to_have_attribute("type", "password")

            # 二次确认重新生成密钥
            el("gitlab-webhook-secret-rotate").click()
            expect(el("gitlab-webhook-rotate-confirm-strip")).to_be_visible()
            rotated_gamma = mutation(
                page,
                "POST",
                f"/api/repositories/{ids[GAMMA.name]}/webhook-secret",
                el("gitlab-webhook-secret-rotate-confirm").click,
            )
            rotated_secret = rotated_gamma["webhookSecret"]
            assert SECRET_PATTERN.fullmatch(rotated_secret or "") and rotated_secret != initial_secret
            expect(panel.get_by_role("status")).to_have_text("Webhook 密钥已重新生成，请同步更新 GitLab 配置。")
            expect(el("gitlab-webhook-secret")).to_have_value(rotated_secret)

            # 刷新页面后核对三仓配置持久化，并在 GitLab 仓库选中态（含多行 Prompt + 43 位密钥卡片）检查 1440x900 与 320x844 布局
            page.reload(wait_until="networkidle")
            for x in EXAMPLES:
                el("repo-select").select_option(str(ids[x.name]))
                expect(el("repo-standards")).to_have_value(x.standard)
                expect(el("repo-specs")).to_have_value(x.spec)
                expect(el("repo-review-prompt")).to_have_value("")
                expect(el("skill-toggle-review")).to_be_checked()
                expect(el("gitlab-webhook-panel")).to_have_count(0)
            el("repo-select").select_option(str(ids[GAMMA.name]))
            expect(el("repo-review-prompt")).to_have_value(GAMMA.review_prompt)
            expect(el("gitlab-webhook-panel")).to_be_visible()
            expect(el("gitlab-webhook-secret")).to_have_attribute("type", "password")
            expect(el("gitlab-webhook-secret")).to_have_value(rotated_secret)
            check_layout(page, 1440, 900, "repositories-desktop", options.artifacts)
            check_layout(page, 320, 844, "repositories-mobile", options.artifacts)

            # 4. 评审页面：触发两个 GitHub 手动任务，再校验 GitLab Webhook 旧密钥 403 与新密钥 open/reopen/update(oldrev) 202 触发评审。
            page.goto(ui + "/reviews", wait_until="networkidle")
            for x, final in ((ALPHA, "SUCCEEDED"), (BETA, "FAILED")):
                repo = ids[x.name]
                el("repo-select").select_option(str(repo))
                el("review-number").fill(str(x.number))
                job = mutation(page, "POST", f"/api/repositories/{repo}/jobs", el("review-trigger").click)
                assert job["number"] == x.number and job["repositoryId"] == repo
                jobs = el("review-jobs")
                if x is ALPHA:
                    assert fixture.model_entered.wait(timeout=15), "Model did not receive first review"
                    expect(jobs.locator('[data-status="RUNNING"]')).to_have_text("运行中")
                    fixture.finish_alpha.set()
                marker = jobs.locator(f'[data-status="{final}"]')
                label = "已完成" if x is ALPHA else "失败"
                expect(marker).to_have_text(label, timeout=25000)
                records = json.loads(fetch(f"{api}/api/repositories/{repo}/jobs", token))["data"]
                assert [(r["number"], r["status"]) for r in records] == [(x.number, final)], records
                page.reload(wait_until="networkidle")
                el("repo-select").select_option(str(repo))
                expect(marker).to_have_text(label)
                expect(el("review-jobs")).not_to_contain_text(f"#{BETA.number if x is ALPHA else ALPHA.number}")

            # 验证旧密钥、全局密钥和缺失密钥一律 403；无 oldrev 的 update 返回 200 不入队
            for invalid_token in (None, initial_secret, GLOBAL_GITLAB_FALLBACK_SECRET):
                code, _ = post_gitlab_webhook(api, invalid_token, 61, "open", GAMMA.mr_heads[61])
                assert code == 403, (invalid_token, code)
            code, _ = post_gitlab_webhook(api, rotated_secret, 62, "update", GAMMA.mr_heads[62], oldrev="   ")
            assert code == 200, code
            assert json.loads(fetch(f"{api}/api/repositories/{ids[GAMMA.name]}/jobs", token))["data"] == []

            # 使用轮换后的新密钥依次发送 open / reopen / update(带 oldrev) Merge Request Hook，均返回 202 并完成评审写回
            for iid, action, oldrev in (
                (61, "open", None),
                (62, "reopen", None),
                (63, "update", "0" * 40),
            ):
                code, _ = post_gitlab_webhook(api, rotated_secret, iid, action, GAMMA.mr_heads[iid], oldrev=oldrev)
                assert code == 202, (iid, action, code)

            gamma_repo = ids[GAMMA.name]
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                gamma_records = json.loads(fetch(f"{api}/api/repositories/{gamma_repo}/jobs", token))["data"]
                if len(gamma_records) == 3 and all(r["status"] == "SUCCEEDED" for r in gamma_records):
                    break
                time.sleep(.15)
            else:
                raise AssertionError(f"GitLab webhook jobs did not complete: {gamma_records}")
            assert {(r["number"], r["status"], r["source"]) for r in gamma_records} == {
                (61, "SUCCEEDED", "webhook"),
                (62, "SUCCEEDED", "webhook"),
                (63, "SUCCEEDED", "webhook"),
            }, gamma_records

            page.reload(wait_until="networkidle")
            el("repo-select").select_option(str(gamma_repo))
            expect(el("review-jobs").locator('[data-status="SUCCEEDED"]')).to_have_count(3)
            for iid in (61, 62, 63):
                expect(el("review-jobs")).to_contain_text(f"#{iid}")

            check_layout(page, 320, 844, "reviews-mobile", options.artifacts)
            check_layout(page, 1440, 900, "reviews-desktop", options.artifacts)

            # 5. 验证写响应自身可更新前端状态，且恢复 BETA 内置 Skill 不影响 ALPHA。
            page.goto(ui + "/repositories", wait_until="networkidle")
            el("repo-select").select_option(str(ids[BETA.name]))
            repo_path = f"/api/repositories/{ids[BETA.name]}"
            page.route("**" + repo_path, lambda route: route.fulfill(status=503))
            skill_path = repo_path + "/skills/review"
            mutation(page, "PUT", skill_path, el("skill-toggle-review").click)
            expect(el("skill-toggle-review")).not_to_be_checked()
            el("skill-restore-review").click()
            mutation(page, "DELETE", skill_path, page.get_by_role("button", name="确认恢复").click)
            expect(el("skill-restore-review")).to_have_count(0)
            el("repo-select").select_option(str(ids[ALPHA.name]))
            expect(el("skill-toggle-review")).to_be_checked()
            expect(el("skill-restore-review")).to_be_visible()

            fixture.verify_inputs(expected_gitlab_mrs=(61, 62, 63))
            assert not failures, failures
            return ids, initial_secret, rotated_secret
        finally:
            fixture.finish_alpha.set()
            browser.close()


def verify_restart(api, token, fixture, ids, initial_secret, rotated_secret):
    def get(path):
        return json.loads(fetch(api + "/api/repositories" + path, token))["data"]

    assert {item["id"] for item in get("")} == set(ids.values())
    for x, status in ((ALPHA, "SUCCEEDED"), (BETA, "FAILED")):
        path = f"/{ids[x.name]}"
        profile = get(path)
        assert profile["remoteId"] == x.repository_id and profile["fullName"] == x.full_name
        assert profile["standardPaths"] == [x.standard] and profile["specPaths"] == [x.spec]
        assert profile["reviewPrompt"] == "" and profile["webhookSecret"] is None and profile["webhookPath"] is None
        skill = get(path + "/skills/review")
        if x is ALPHA:
            assert skill["custom"] and skill["enabled"] and skill["content"] == x.skill
        else:
            assert not skill["custom"] and "name: merge-request-review" in skill["content"]
        jobs = get(path + "/jobs")
        assert [(j["number"], j["status"], j["headSha"], j["source"]) for j in jobs] == [
            (x.number, status, x.head_ref, "manual")]

    # 验证重启后 GitLab 仓库的 reviewPrompt 与轮换后的 webhookSecret 完整保留并继续生效
    gamma_path = f"/{ids[GAMMA.name]}"
    gamma_profile = get(gamma_path)
    assert gamma_profile["platform"] == "gitlab" and gamma_profile["remoteId"] == GAMMA.repository_id
    assert gamma_profile["fullName"] == GAMMA.full_name
    assert gamma_profile["reviewPrompt"] == GAMMA.review_prompt
    assert gamma_profile["webhookPath"] == "/gitlab/webhooks/merge-requests"
    assert gamma_profile["webhookSecret"] == rotated_secret

    assert post_gitlab_webhook(api, initial_secret, 64, "open", GAMMA.mr_heads[64])[0] == 403
    assert post_gitlab_webhook(api, rotated_secret, 64, "open", GAMMA.mr_heads[64])[0] == 202
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        gamma_jobs = get(gamma_path + "/jobs")
        if len(gamma_jobs) == 4 and all(j["status"] == "SUCCEEDED" for j in gamma_jobs):
            break
        time.sleep(.15)
    else:
        raise AssertionError(f"Post-restart GitLab webhook job did not finish: {gamma_jobs}")
    assert {(j["number"], j["status"], j["headSha"], j["source"]) for j in gamma_jobs} == {
        (iid, "SUCCEEDED", GAMMA.mr_heads[iid], "webhook") for iid in (61, 62, 63, 64)
    }
    fixture.verify_inputs(expected_gitlab_mrs=(61, 62, 63, 64))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / "target/code-review-agent-0.0.1-SNAPSHOT.jar")
    parser.add_argument("--browser", help="系统 Chrome/Chromium 路径；省略则使用 Playwright Chromium")
    parser.add_argument("--artifacts", type=Path, help="可选：保存四张视口截图")
    options = parser.parse_args()
    if not options.jar.is_file():
        parser.error("先用 JDK 21 执行 mvn -Pproduction clean package；详见同目录 README.md")
    if options.artifacts:
        options.artifacts.mkdir(parents=True, exist_ok=True)
    token = secrets.token_urlsafe(32)
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if os.environ.get("JAVA_HOME") else "java"
    with tempfile.TemporaryDirectory(prefix="review-smoke-") as temp, \
            serve_fixture() as (fixture, github_port, gitlab_port):
        assert github_port != gitlab_port
        tmp = Path(temp)
        api_port = free_port()
        api = f"http://127.0.0.1:{api_port}"
        gh_upstream = f"http://127.0.0.1:{github_port}"
        gl_upstream = f"http://127.0.0.1:{gitlab_port}"
        args = [java, "-jar", str(options.jar.resolve()), "--server.address=127.0.0.1", f"--server.port={api_port}",
                f"--review.github.base-url={gh_upstream}", "--review.github.token=fixture-only",
                "--review.gitlab.webhook-enabled=true", f"--review.gitlab.base-url={gl_upstream}",
                "--review.gitlab.token=fixture-only",
                f"--review.gitlab.webhook-secret={GLOBAL_GITLAB_FALLBACK_SECRET}",
                f"--spring.ai.openai.base-url={gh_upstream}",
                f"--spring.ai.openai.chat.base-url={gh_upstream}", "--spring.ai.openai.api-key=fixture-only",
                "--spring.ai.openai.chat.api-key=fixture-only", "--spring.ai.openai.chat.options.model=smoke",
                "--spring.ai.retry.max-attempts=1", f"--spring.datasource.url=jdbc:sqlite:{tmp.as_posix()}/review.db"]
        env = {**os.environ, "REVIEW_WORKBENCH_TOKEN": token}
        with service(args, ROOT, env, api + "/api/repositories", token, tmp / "spring.log"):
            ids, initial_secret, rotated_secret = run_browser(
                options, fixture, github_port, gitlab_port, api, api, token)
        with service(args, ROOT, env, api + "/api/repositories", token, tmp / "spring-restart.log"):
            verify_restart(api, token, fixture, ids, initial_secret, rotated_secret)
    print("PASS: alpha SUCCEEDED, beta FAILED, intranet HTTP subgroup GitLab gamma webhook (open/reopen/update) "
          "SUCCEEDED; reviewPrompt injected only into review task with JSON guardrail; webhook panel copy/reveal/"
          "rotate (old secret 403, new secret 202); desktop/320px layout; persisted across Spring restart.")


if __name__ == "__main__":
    main()
