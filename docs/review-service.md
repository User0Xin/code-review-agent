# 审查服务配置与运行

审查服务支持 GitHub Pull Request 和 GitLab Merge Request。两者共用审查流程：读取指定提交的 diff、spec 和编码规范，回写中文评论，并在复审时读取历史讨论。GitLab 还支持根据积累的发现创建待人审核的编码规范修订；GitHub 接入不创建分支或修订 PR。

本文描述已实现的配置与恢复机制。本地测试中的 GitLab 和模型由替身提供；测试通过不代表已经配置真实凭据、登记线上 webhook、部署服务或执行过真实审查。

浏览器管理入口、按仓库配置文档位置和导入指令，见[代码评审工作台](workbench.md)。下方单仓库配置仍可用于原有 webhook 接入。

## 部署配置

配置定义见 [application.yaml](../src/main/resources/application.yaml)。需要 JDK 21、Maven、可读写的持久化目录，以及能访问 GitLab 和模型服务的网络。

### GitHub：接入本仓库

默认目标是 [User0Xin/code-review-agent](https://github.com/User0Xin/code-review-agent)，数字 ID 为 `1418627378`。迁移到其他仓库时同时设置 `REVIEW_GITHUB_REPOSITORY`（`owner/repo`）和 `REVIEW_GITHUB_REPOSITORY_ID`（可用 `gh api repos/owner/repo --jq .id` 查询）。服务同时校验事件中的名称和 ID，不使用 payload 提供的 URL 访问仓库。

1. 设置 `REVIEW_GITHUB_TOKEN`（仅该仓库；Contents 读、Pull requests 读写）和 `REVIEW_GITHUB_WEBHOOK_SECRET`（独立生成的随机值）。模型沿用下方的 `OPENAI_*` 配置。
2. 用 JDK 21 执行 `mvn package`。若只公开 GitHub 入口，运行 `java -jar target/code-review-agent-0.0.1-SNAPSHOT.jar --server.address=127.0.0.1 --server.port=18089 --review.gitlab.webhook-enabled=false`。
3. 本地可用 `cpolar http -proto=https 18089` 获取 HTTPS 地址。在仓库 [Settings → Webhooks](https://github.com/User0Xin/code-review-agent/settings/hooks) 登记 `https://<公网域名>/github/webhooks/pull-requests`，选择 `application/json`、填写同一签名密钥、启用 SSL 校验，只订阅 **Pull requests**。使用临时域名时，隧道重启后需核对并更新 webhook URL。
4. 在 Recent deliveries 确认 GitHub 发送的 `ping` 返回 200。打开、重新打开 PR 或向其源分支推送提交时，`pull_request` 返回 202 表示已入队。审查结果查看 PR 评论和 SQLite 的 `review_record`。没有发现时不会为了报成功而发评论。

入口按原始请求体验证 [GitHub 的 HMAC-SHA256 签名](https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries)。未配置密钥返回 503；签名错误返回 403。审查按入队顺序运行，最多等待 32 项。队列满时返回 503；队列存在内存中，进程异常退出后可从 Recent deliveries 重投未处理事件。GitHub 和 GitLab 的历史按平台隔离：在 SQLite 里，GitHub 的 `project_id` 为仓库数字 ID 的相反数，GitLab 仍为原项目 ID。

GitHub 行评论使用原生 review thread，概览评论发在 PR 会话中。若 GitHub 拒绝行位置，回退的概览评论会注明路径、左右侧和行号，并链接到审查时两个提交的比较页。普通 PR 留言没有回复线程，服务不会把其它留言算作某一条发现的回复。

服务核对 diff 版本后才写回评论或解决讨论；一旦发现版本已变化，就停止应用本轮余下的审查结论，保留已写回的发现。若 GitHub 返回的文本补丁不完整，审查按失败记录。

若维护者删除了先前发布的评论，服务在确认该讨论已不在当前 PR 后，会保留本地历史，但不再用它过滤或解决本轮的发现。若被删的是失败通知，下次失败可以发布新通知。网络错误或无法读取评论列表时，服务仍按读取或清理失败处理。

### GitLab 与模型

- `GITLAB_BASE_URL`：GitLab 实例根地址（支持域名、纯 IPv4 地址、多级子组仓库以及内网 `http://` 或 `https://`）；也可填写以 `/api/v4` 结尾的 API 根地址。当 `GITLAB_BASE_URL` 使用 `https://` 时，工作台仅允许登记 `https://` 仓库链接；使用 `http://` 时允许同主机同端口的 `http://` 仓库链接。
- `GITLAB_PROJECT_ID`：未通过工作台登记时的单个被审查仓库数字项目编号；工作台已登记的被审查仓库按各自绑定的平台数字 ID 独立路由。
- `GITLAB_TOKEN`：审查服务专用账号的访问令牌（支持个人/项目/群组访问令牌 `PRIVATE-TOKEN` 及 OAuth2 访问令牌 `Authorization: Bearer`），需具备 API 及被审查仓库的读取、评论、解决讨论、创建源分支与提交、创建合并请求权限。审查服务用令牌查询自己的账号，排除该账号的讨论回复。
- `GITLAB_CA_CERT_PATH`（`review.gitlab.ca-cert-path`）：可选。内网 GitLab 使用私有 CA 或自签 X.509 证书且未开启跳过校验时，指定本地 PEM 格式证书文件路径（支持单张或多张证书链），在保留主机名/IP SAN 校验的前提下信任该证书；路径或 PEM 无效时启动快速失败。
- `GITLAB_SKIP_TLS_VERIFY`（`review.gitlab.skip-tls-verify`）：可选，默认 `false`。设为 `true` 时，仅对 GitLab 出站适配器（含合并请求审查与编码规范修订）跳过服务端证书链与主机名/纯 IP SAN 校验，启动时记录一条 `WARN` 日志；不会修改 JVM 全局默认 `SSLContext`，GitHub 与模型服务连接仍严格校验 TLS。
- `OPENAI_BASE_URL`：OpenAI 兼容模型服务根地址。本项目配置会追加 `/v1/chat/completions`，这里填写到主机及端口，避免重复 `/v1`。
- `OPENAI_API_KEY`：模型服务凭据。
- `OPENAI_MODEL`：服务实际提供的模型名称。
- `REVIEW_AI_READ_TIMEOUT`（`review.ai.read-timeout`）：模型单次 HTTP 响应体读取超时，默认 `600s`（10 分钟），适配默认带思维链推理的模型。
- `REVIEW_STANDARDS_BRANCH`：规范分支，例如 `dev`。空值时使用被审查仓库的默认分支。

模型调用使用文本 JSON 契约，不依赖函数工具。每次从规范分支的固定提交重新选择并读取编码规范；合并请求中尚未生效的规范修改不会改变这次审查依据。lint 配置、依赖目录和生成目录不当作编码规范。

### 仓库中的 spec

服务从本次审查对应提交的 `docs/` 目录列出候选文档，排除已选作编码规范的文件。模型从清单中选择 spec 文档，服务校验路径后读取正文。合并请求描述只能补充已有 spec。没有选中任何 spec 文档时，服务在审查记录中标记跳过 spec，继续检查编码规范和缺陷。

### 阈值与等待

- `REVIEW_REVISION_N`：自上次总结以来的新发现触发数量，默认 `20`。
- `REVIEW_REVISION_M`：总结时同类发现的最低数量，默认 `3`。
- `review.diff-wait.max-attempts`：diff 等待总次数，默认 `3`。
- `review.diff-wait.interval`：重试间隔，默认 `2s`。
- `review.gitlab.request-timeout`：GitLab 请求超时，默认 `30s`。

后三项配置可通过启动参数覆盖，例如 `--review.diff-wait.max-attempts=5 --review.diff-wait.interval=3s`。N 和 M 小于 1 时按 1 处理。

每次审查结束检查是否需要修订。只有编码规范类和缺陷类发现参与；达到触发条件后，逐条读取讨论中除服务账号之外的全部回复，按最终态度判定误报并保存理由。误报排除后仍需达到阈值。仅把讨论标成已解决不代表误报；不足 M 的类别继续积累。

## 构建与启动

在仓库根目录执行：

```powershell
mvn clean test
mvn test
mvn -DskipTests package
```

前两条分别验证干净构建和增量构建，与 CI 保持一致。测试通过 webhook 观察讨论、持久化记录和修订行为；HTTP 传输测试使用本机替身，不请求真实 GitLab，也不调用真实模型。

运行前从部署环境或秘密管理服务注入凭据，并设置持久化文件路径。示例仅展示非敏感参数：

```powershell
$env:REVIEW_DATABASE_PATH = 'D:/service-data/review-records.db'
$env:GITLAB_BASE_URL = 'https://gitlab.example.com'
$env:GITLAB_PROJECT_ID = '123'
$env:REVIEW_STANDARDS_BRANCH = 'dev'
java -jar target/code-review-agent-0.0.1-SNAPSHOT.jar
```

数据库父目录需预先存在且可写。默认监听端口为 `8088`，可用 `--server.port=8088` 等 Spring Boot 参数覆盖。运行前还需配置 GitLab 令牌和模型服务凭据。

## 配置 webhook

在被审查仓库登记合并请求事件，URL 指向：

```text
POST https://<服务入口>/gitlab/webhooks/merge-requests
X-Gitlab-Event: Merge Request Hook
Content-Type: application/json
```

审查服务处理 `object_kind=merge_request` 且 `action=open`、`action=reopen`，以及带非空 `oldrev` 的 `action=update`。只改标题、描述或指派人等没有新代码的更新不触发审查。未登记单仓模式下配置了项目编号后，其他项目的事件被忽略。

服务按 webhook 的 `last_commit.id` 核对 diff，并用 `head_sha`、`base_sha`、`start_sha` 三个提交标识固定本次 diff version；模型审查后再次核对完整版本，即使源分支提交未变、目标分支改变导致 diff 改变，也会停止写回。过大的或被截断的 diff 按失败处理。可挂行的发现写成行讨论；GitLab 明确拒绝行位置时回退为单独概览讨论。其他写回失败保留已经成功写回的发现，并说明未写上的数量。

未登记到工作台的原有 GitLab 仓库同步处理，入口超时应覆盖文件读取和模型调用耗时。HTTP 200 表示事件已处理，不表示审查一定成功。设置 `REVIEW_GITLAB_WEBHOOK_SECRET` 后端点会校验 `X-Gitlab-Token`；未设置时仅原有未登记模式保留原行为，部署入口应通过内网或反向代理限制访问。工作台中已登记的 GitLab 被审查仓库优先按该仓库独立的 Webhook 密钥常量时间校验 `X-Gitlab-Token`（仅当该仓库未设置独立密钥时才回退 `REVIEW_GITLAB_WEBHOOK_SECRET`，两者皆空返回 HTTP 503，不匹配返回 HTTP 403；在工作台重新生成密钥后旧密钥立即失效）；验签通过的触发事件进入异步队列去重并返回 HTTP 202 表示受理，结果可在工作台及合并请求中查看。

## 三份随包发布的指令

- [审查指令](../src/main/resources/skills/review/SKILL.md)：分别选择 spec、选择编码规范、执行审查，规定三种类别、中文评论、历史发现匹配和 Fowler 坏味道提示。编码规范优先于通用提示。
- [误报判定指令](../src/main/resources/skills/false-positive/SKILL.md)：每条候选发现独立判定，阅读全部外部回复的最终态度，输出布尔结论和一句理由。
- [总结指令](../src/main/resources/skills/summary/SKILL.md)：总结时归类，输出原文精确替换片段、依据的发现 ID 和理由。新文本跟随原文件语言，看不出时用中文。

审查服务将对应指令文档全文作为系统消息注入；若工作台为该被审查仓库配置了非空的自然语言「审查规则 Prompt」，仅在 `review` 审查执行阶段向系统消息末尾追加该仓库的审查规则与不可覆盖的 JSON 输出契约护栏（不影响文档路径选择、误报判定和总结指令）。模型输出必须符合固定 JSON 结构。审查服务再次检查路径、字段、发现资格、阈值和原文唯一性。只修改已有编码规范文件的局部段落，不新建编码规范文件。对不上的替换保持未总结，合格替换可以继续提交；修订标题和按文件组织的描述为中文。

指令位于 `src/main/resources/skills/`，随 JAR 发布；修改后需要重新构建并部署。

## SQLite 持久化与中断恢复

`REVIEW_DATABASE_PATH` 默认是当前工作目录下的 `./review-records.db`。部署时应使用固定绝对路径并挂载持久化卷；重新部署继续使用同一个文件。连接池限制为单连接。启动时创建缺失表，并在旧数据库上补充新字段，保留已有记录。

数据库保存审查记录、发现、当前失败说明索引、编码规范修订和总结检查点。审查记录包含触发原因、提交、spec 是否跳过、实际读入的文档路径、成败、失败阶段和失败说明编号；总结失败另记 `summary_error`。发现保留讨论及代码位置、类别、引用、正文、提交、误报结论与理由、所属修订。数据库不保存完整提示词或模型原始回复。

审查失败时尝试只保留最新一条中文概览说明，正文只有原因和时间；后续成功时删除。GitLab 不能写入或清理说明时，通知错误留在审查记录，不抹掉已经保存的发现。模型 SDK 错误在边界转为固定原因，避免把请求或原始回复带入记录。

总结或创建修订失败不另发通知，下一次审查结束重试，没有独立定时重试任务。创建远端修订前先保存 `PREPARING` 提案，包括固定基线提交、源分支、文件内容和发现 ID。重启后先用同一源分支寻找已经创建的修订；远端已提交但尚未创建合并请求时核对文件并继续创建，避免重复提交或打开第二份修订。尚未打开的提案在重试前重判相关回复，已被开发者否定的依据不能继续发布。

已有一份打开的修订时，其他发现继续积累。修订被使用的发现记录所属修订并停止计数；即使修订未合并便关闭，也不放回待总结。只有后续新产生的发现重新积累。服务不会批准或合并这些修订。

## 设计与实现索引

[设计地图 #1](https://github.com/User0Xin/code-review-agent/issues/1) 的 13 项设计子 issue 已完成，设计结果为 [spec #16](https://github.com/User0Xin/code-review-agent/issues/16)。该 spec 的实现子 issue #17–#24 已完成，并进入 `main`；实现收口提交为 [31f96b3](https://github.com/User0Xin/code-review-agent/commit/31f96b3babaea98e8e1ce377703f5463843bbee9)。

2026-10-27 完成核验时，95 项测试通过 `mvn clean test` 和 `mvn test`；`mvn -DskipTests package` 成功，生成的 JAR 包含审查、误报判定、总结三份指令。测试覆盖本机 HTTP 替身、SQLite 旧库升级及重启恢复。真实凭据配置、线上 webhook 登记、部署和第一次真实审查未在此次实现中执行。
