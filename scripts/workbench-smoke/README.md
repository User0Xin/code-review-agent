# 本机工作台验收

用浏览器操作真实生产 jar 内的页面，经过同源 Spring API、SQLite、GitHub 适配器、内网 GitLab 适配器和模型适配器，不启动 Vite。外部服务由 Python 在本机两个独立 loopback 临时端口模拟（一个端口提供 GitHub 与 OpenAI 兼容模型接口，另一个独立端口模拟内网 HTTP GitLab 实例，避免 `RepositoryAccess` 主机+端口唯一性冲突）。脚本创建自己的数据库和访问令牌，不需要真实凭据或真实 PR/MR。

准备 JDK 21、Maven、脚手架支持的 Node.js 版本、Python 3.9+，在仓库根目录执行：

```sh
mvn -Pproduction clean package
python scripts/workbench-smoke/jar_check.py
python -m pip install playwright
python -m playwright install chromium
python scripts/workbench-smoke/run.py --artifacts target/workbench-smoke
python scripts/workbench-smoke/details_check.py --artifacts target/details-check
```

使用系统 Chrome 时，可跳过下载 Chromium，改传 `--browser "C:/Program Files/Google/Chrome/Application/chrome.exe"`。设置 `JAVA_HOME` 时，脚本使用其中的 Java。脚本自动启动、关闭本地服务并清理临时数据库；截图只在指定 `--artifacts` 时保存。

`jar_check.py` 不需要 Playwright，只用标准库实际启动 jar 检查路由、资源、401/503、webhook 验签、任务去重、老 schema 升级（含旧 `repository_profile` 表自动补齐 `review_prompt` 与已有 GitLab 仓库 43 位随机 `webhook_secret` 回填、GitHub 保持 `NULL`）、`reviewPrompt` 边界校验、GitLab 独立密钥轮换（旧密钥 403、新密钥 202）、内网 HTTP GitLab 任务详情外链和重启保留/中断规则；日志及结果在 `target/jar-check/`。它不代表浏览器验收。

浏览器脚本 `run.py` 依次登记两个 GitHub 仓库（填写各自的规范和 spec 路径、导入不同的自定义 review Skill，并确认不显示 `gitlab-webhook-panel`），再登记一个内网 HTTP 多级子组 GitLab 仓库并填写、修改多行「审查规则 Prompt」。随后在 `gitlab-webhook-panel` 中验证完整 Webhook URL、默认掩码 43 位 `webhookSecret`、键盘显隐切换、一键复制（含内网非 HTTPS 环境下的 `execCommand` 回退）以及二次确认重新生成密钥。评审阶段分别触发两个 GitHub PR（第一个观察到运行中后成功，第二个收到刻意构造的非法模型 JSON 显示失败），再核对 GitLab `POST /gitlab/webhooks/merge-requests` 在旧密钥/全局密钥下立即返回 `403`、无 `oldrev` 的 `update` 返回 `200` 不入队、新密钥发送 `open` / `reopen` / 带 `oldrev` 的 `update` 返回 `202` 触发异步审查并向模拟 GitLab MR 写回评论。脚本在模型 fixture 侧断言 `reviewPrompt` 与 JSON 契约护栏仅在 `task="review"` 阶段注入（`select_*` 阶段未注入）且未串入其他仓库，并完成桌面 `1440x900` 与 `320x844` 窄屏布局检查。

最后，浏览器禁用第二个仓库的自定义 Skill 并恢复内置指令。脚本停止首个 Spring 进程，使用同一份临时 SQLite 文件启动全新的进程，通过管理 API 与真实 GitLab Webhook 核对两类仓库的配置、有效 Skill、历史记录以及保存的 `reviewPrompt` 与轮换后的 `webhookSecret` 重启后完整保留并继续生效。成功时输出以 `PASS:` 开头。此验收不能证明真实平台的权限配置或在线模型表现。

`details_check.py` 使用独立临时数据库和本机平台/模型替身：升级旧任务表并放入同版本旧历史，验证详情不猜测关联；运行成功零发现、明确拒绝造成的部分发布和同版本重试，核对实际发布正文、数量及讨论链接。浏览器从真实 jar 打开详情并连点重试，检查服务端返回的任务定位、HTML 作为文本、桌面/320px 布局，以及跨仓库和同仓库切任务的延迟响应。随后强制结束一个已保存首条发现、尚无审查记录的进程，检查重启保留结果且不重放；再模拟记录已保存、任务尚未收尾的恢复窗口。

该脚本同样支持 `--browser` 指定系统 Chrome。`--skip-browser` 仅供后端定位，输出会明确标记浏览器未验，不能作为完整发布验收。
