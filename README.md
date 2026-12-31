# Code Review Agent

面向 GitHub 与 GitLab 的自动化代码**审查服务**，内嵌单包交付的 Vue 3 代码评审工作台。

审查服务在收到平台 Webhook 或工作台手动触发后，按固定提交读取**合并请求**（及 GitHub Pull Request）的完整 diff、**规范分支**上的**编码规范**与变更提交中的 **spec**，结合**被审查仓库**独立配置的自然语言「审查规则 Prompt」与**指令文档**调用 OpenAI 兼容模型，将**编码规范**（含**通用坏味道**）、**缺陷**与 **spec** 三类**审查类别**的中文行**评论**或**概览讨论**写回远端，并在复审时跟踪既有讨论消解；对于 GitLab 被审查仓库，还支持在积累足够**发现**并完成外部回复**误报**判定后，自动起草待人审核的**编码规范修订**合并请求。

## 核心能力

- **多平台与内网 GitLab 接入**：支持 GitHub（HTTPS）与 GitLab（支持公网域名、内网 `http://`、纯 IPv4 地址、非标端口、`group/sub1/sub2/repo` 多级子组，以及私有 CA 或自签 HTTPS 证书）上的多个被审查仓库统一接入；平台访问令牌与模型密钥仅保存在服务端。
- **固定版本依据与复审去重**：按 `(head_sha, base_sha, start_sha)` 锁定单次审查的 diff 版本（写回前再次核对版本，防止过期评论错挂）；每次从规范分支固定提交读取编码规范、从变更 `head` 提交读取 spec；复审时读取历史发现与讨论回复，自动跳过未解决或开发者已表明无需修改的同一发现，并自动解决已消除的历史讨论。
- **每仓库自然语言审查规则与自定义指令文档**：除配置仓库内编码规范路径与 spec 路径外，支持为每个被审查仓库单独填写多行自然语言「审查规则 Prompt」（优先级高于通用坏味道，无仓库规范文件时亦可独立生效，且严格保持固定 JSON 输出契约）；同时支持按 `review`、`false-positive`、`summary` 三个环节导入、启停自定义 `SKILL.md` 指令文档或随时恢复内置指令文档。
- **GitLab 每仓库独立 Webhook 密钥与编码规范修订**：登记 GitLab 被审查仓库（或旧库平滑升级）时自动生成 43 位高强度随机 Webhook 密钥，支持在工作台显隐查看、一键复制（兼容内网非 HTTPS 剪贴板回退）与二次确认重新生成（旧密钥立即失效）；GitLab 被审查仓库的编码规范类与缺陷类发现达到阈值并排除误报后，自动在规范分支上创建编码规范修订合并请求。
- **单包工作台、评审任务详情与安全重试**：前后端打包为单一可执行 JAR，使用单文件 SQLite 持久化配置、审查记录、发现与编码规范修订状态（启动幂等迁移，重启不自动重放中断任务）；支持查看单次评审任务的完整 diff 版本、实际采用的文档路径、已发布发现与评论跳转链接、脱敏失败阶段及手动安全重试。

## 技术栈与单包架构

| 层级 | 技术选型与版本 | 用途说明 |
| --- | --- | --- |
| 后端运行时与框架 | Java 21、Spring Boot `3.5.8` | Web 服务、静态资源托管、Webhook 入口、管理 API 与任务队列编排 |
| 模型集成 | Spring AI `1.1.2`（`spring-ai-starter-model-openai`） | 调用 OpenAI 兼容 `/v1/chat/completions` 接口，采用严格文本 JSON 契约（不依赖函数工具调用）与最多 6 次指数退避重试 |
| 持久化与平滑迁移 | SQLite（`sqlite-jdbc 3.53.4.0`）、MyBatis-Plus `3.5.17` | 单进程单连接 SQLite 持久化；启动建表并由 `ReviewDatabaseMigration` 无损补齐旧库缺失字段 |
| 平台出站通信 | JDK `java.net.http.HttpClient` | GitHub REST API 与 GitLab REST API v4 通信；GitLab 客户端使用独立 `SSLContext`，不污染 JVM 全局默认 TLS |
| 工作台前端 | Vue `3.5`、TypeScript `5.7`、Vite `6`、Pinia `2.3`、Vue Router `4.5`、Vue I18n `11.0` | 被审查仓库管理、指令文档导入、Webhook 接入指引、评审任务列表、详情抽屉与失败重试；生产构建内嵌至 JAR 的 `BOOT-INF/classes/static/` |
| 架构与自动化验收 | JUnit 5、ArchUnit `1.5.1`、Python Playwright | 机械校验分层边界（`ArchitectureRulesTest`）、本机 HTTP/HTTPS 平台替身回归及真实生产 JAR 浏览器端到端烟测 |

## 快速开始

### 环境要求

- **构建机**：JDK 21、Maven 3.9+、Node.js 22+、npm
- **运行机（单包部署）**：仅需 Java 21（无需安装 Node.js、npm、Vite 或保留源码），以及可访问目标代码托管平台与 OpenAI 兼容模型服务的网络

### 1. 单包生产构建与启动（推荐）

在项目根目录执行 `production` profile 构建，按 `web/package-lock.json` 自动完成 `npm ci`、前端类型检查与打包、静态资源内嵌及后端测试：

```sh
mvn -B -ntp -Pproduction clean package
```

> 注意：普通 `mvn package` 仅编译后端、不保证打包最新前端静态资源；生产交付与全链路验收请始终使用 `-Pproduction`。

准备持久化目录并注入服务端环境变量后启动单包服务（默认监听 `http://127.0.0.1:8088`，可用 `--server.port=8088` 覆盖）：

```sh
export REVIEW_WORKBENCH_TOKEN="replace-with-strong-admin-token"
export REVIEW_DATABASE_PATH="/var/lib/code-review-agent/review-records.db"

export OPENAI_BASE_URL="https://api.openai.com"
export OPENAI_API_KEY="replace-with-model-api-key"
export OPENAI_MODEL="gpt-4.1"

# 按需配置 GitHub 或内网/公网 GitLab 出站凭据
export REVIEW_GITHUB_TOKEN="replace-with-github-pat"
export REVIEW_GITHUB_WEBHOOK_SECRET="replace-with-github-webhook-secret"

export GITLAB_BASE_URL="https://gitlab.example.internal"
export GITLAB_TOKEN="replace-with-gitlab-token"
# 内网自签或私有 CA HTTPS GitLab 按需二选一：
# export GITLAB_CA_CERT_PATH="/etc/ssl/certs/internal-gitlab-ca.pem"
# export GITLAB_SKIP_TLS_VERIFY="true"

java -jar target/code-review-agent-0.0.1-SNAPSHOT.jar
```

浏览器访问 `http://127.0.0.1:8088/repositories`，输入 `REVIEW_WORKBENCH_TOKEN` 解锁工作台（口令仅保存在当前浏览器标签页的 `sessionStorage` 中），即可登记被审查仓库、填写审查规则 Prompt、复制该 GitLab 被审查仓库的 Webhook URL 与独立 Secret Token，或切换到 `/reviews` 手动触发评审。

### 2. 前后端分离开发模式

本地单独调试前端界面时，可分别启动后端与 Vite 开发服务器（Vite 默认监听 `http://127.0.0.1:8080` 并将 `/api` 代理至 `http://127.0.0.1:8088`）：

```sh
# 终端 1：配置环境变量（至少设置 REVIEW_WORKBENCH_TOKEN）后启动后端
mvn spring-boot:run

# 终端 2：安装前端依赖并启动 Vite
npm --prefix web ci
npm --prefix web run dev
```

## 核心环境变量速查表

完整默认配置见 [src/main/resources/application.yaml](src/main/resources/application.yaml)。

| 环境变量（对应属性） | 默认值 | 说明 |
| --- | --- | --- |
| `REVIEW_WORKBENCH_TOKEN`（`review.workbench.token`） | 空（未启用管理 API） | 工作台管理口令；未设置时 `/api/**` 返回 HTTP `503`，口令缺失或错误返回 `401` |
| `REVIEW_DATABASE_PATH` | `./review-records.db` | SQLite 数据库文件路径（生产环境建议使用父目录已存在且可写的固定绝对路径；单文件仅供单进程读写） |
| `OPENAI_BASE_URL` | `https://api.openai.com` | OpenAI 兼容模型服务根地址；Spring AI 会自动拼接 `/v1/chat/completions`，**请勿重复添加 `/v1`** |
| `OPENAI_API_KEY` | `dev` | 模型服务访问密钥 |
| `OPENAI_MODEL` | `gpt-6.1-sol` | 模型服务实际提供的模型名称 |
| `REVIEW_AI_READ_TIMEOUT`（`review.ai.read-timeout`） | `600s` | 模型单次非流式 HTTP 响应体读取超时（适配长推理耗时模型） |
| `REVIEW_GITHUB_TOKEN` | 空 | GitHub 出站访问令牌（需目标被审查仓库 Contents 只读、Pull requests 读写权限） |
| `REVIEW_GITHUB_WEBHOOK_SECRET` | 空 | GitHub 入站 Webhook HMAC-SHA256 签名密钥（`X-Hub-Signature-256`） |
| `REVIEW_GITHUB_REPOSITORY` / `REVIEW_GITHUB_REPOSITORY_ID` | `User0Xin/code-review-agent` / `1418627378` | 未在工作台登记时的单仓库兼容目标名称与数字 ID |
| `GITLAB_BASE_URL` | 空 | GitLab 实例根地址（或 `/api/v4` 地址），支持域名、纯 IPv4 及内网 `http://` 或 `https://` |
| `GITLAB_TOKEN` | 空 | GitLab 审查服务专用账号令牌（兼容个人/项目访问令牌与 OAuth2 访问令牌；需 API、读取仓库、评论、解决讨论、创建分支/提交与创建合并请求权限） |
| `GITLAB_CA_CERT_PATH`（`review.gitlab.ca-cert-path`） | 空 | 内网 GitLab 私有 CA 或自签 X.509 PEM 证书路径（保留主机名/IP SAN 校验，无效路径启动快速失败） |
| `GITLAB_SKIP_TLS_VERIFY`（`review.gitlab.skip-tls-verify`） | `false` | 设为 `true` 时仅对 GitLab 出站客户端跳过证书链与纯 IP SAN 校验，不影响 GitHub 与模型服务 TLS |
| `REVIEW_GITLAB_WEBHOOK_SECRET`（`review.gitlab.webhook-secret`） | 空 | GitLab 全局回退与未登记单仓模式的 `X-Gitlab-Token` 密钥；**工作台已登记的 GitLab 被审查仓库优先使用各自自动生成的独立 Webhook 密钥** |
| `GITLAB_PROJECT_ID` | `0` | 未在工作台登记时的单个 GitLab 被审查仓库数字项目编号 |
| `REVIEW_STANDARDS_BRANCH`（`review.standards.branch`） | 空 | 规范分支名称（如 `dev`）；留空时读取被审查仓库在平台侧设置的仓库缺省分支（`default_branch`） |
| `REVIEW_REVISION_N` / `REVIEW_REVISION_M` | `20` / `3` | 触发编码规范修订所需的新增发现阈值 `N`，以及同类发现纳入修订的最小组规模 `M` |

## 页面、管理 API 与 Webhook 入口概览

### 工作台页面（同源 JAR 托管）

- `/`、`/repositories`：被审查仓库登记与编辑（编码规范路径、spec 路径、自然语言审查规则 Prompt）、GitLab Webhook 接入面板（URL 与独立密钥显隐/复制/轮换）、三环节 `SKILL.md` 指令文档管理。
- `/reviews`：按被审查仓库输入变更编号手动触发评审、查看最近 100 条评审任务状态、打开单次任务详情及对失败或中断任务发起安全重试。

### 管理 API（`Authorization: Bearer <REVIEW_WORKBENCH_TOKEN>`，统一返回 `Result<T>`）

- `GET /api/repositories`、`POST /api/repositories`、`GET /api/repositories/{id}`、`PUT /api/repositories/{id}`：查询、登记与更新被审查仓库配置。
- `POST /api/repositories/{id}/webhook-secret`：重新生成指定 GitLab 被审查仓库的独立 Webhook 密钥。
- `GET /api/repositories/{id}/skills/{slot}`、`PUT /api/repositories/{id}/skills/{slot}`、`DELETE /api/repositories/{id}/skills/{slot}`：管理 `review`、`false-positive`、`summary` 指令文档。
- `GET /api/repositories/{id}/jobs`、`POST /api/repositories/{id}/jobs`、`GET /api/repositories/{id}/jobs/{jobId}`：查询评审任务列表、手动触发/重试评审（HTTP `202` 受理并按完整 diff 版本去重）、查询单次评审任务详情。

### 平台入站 Webhook（独立验签，不使用管理口令）

- `POST /github/webhooks/pull-requests`：校验 `X-Hub-Signature-256` 原始请求体签名，受理 `pull_request` 的 `opened`、`reopened`、`synchronize` 事件。
- `POST /gitlab/webhooks/merge-requests`：校验 `X-Gitlab-Token`（已登记仓库独立密钥优先，未设回退全局密钥），受理 `Merge Request Hook` 的 `open`、`reopen` 及带非空 `oldrev` 的 `update` 事件（纯标题/描述/指派人修改不触发审查；可通过 `--review.gitlab.webhook-enabled=false` 显式关闭）。

## 目录结构

```text
code-review-agent/
├── src/main/java/com/agent/codereviewagent/
│   ├── common/         Result<T> 统一响应包装与状态码定义
│   ├── config/         配置属性、SQLite 启动平滑迁移、管理鉴权与前端路由转发
│   ├── controller/     工作台管理 API 与 GitHub / GitLab Webhook 控制器
│   ├── integration/    GitHub、GitLab（含独立 TLS 客户端）与 OpenAI 兼容模型适配器
│   ├── mapper/         MyBatis-Plus SQLite Mapper
│   ├── models/         请求/响应 DTO（models/dto）与持久化实体（models/entity）
│   ├── service/        审查编排、任务队列去重、任务详情、仓库档案与编码规范修订服务
│   └── utils/          时钟与等待抽象
├── src/main/resources/
│   ├── application.yaml
│   ├── db/             SQLite 建表脚本（schema.sql、repository-profiles.sql）
│   └── skills/         内置指令文档（review、false-positive、summary）
├── src/test/java/      ArchUnit 架构约束测试、控制器与传输替身测试、SQLite 旧库升级与重启测试
├── web/                Vue 3 + TypeScript 工作台前端源码与交互验证脚本
├── scripts/workbench-smoke/
│   ├── jar_check.py        Python 标准库生产 JAR 路由、鉴权、旧库升级、密钥轮换与重启烟测
│   ├── run.py              Playwright 双平台配置、审查规则 Prompt 注入、Webhook 与 320px 窄屏验收
│   ├── details_check.py    Playwright 评审任务详情、部分写回、中断恢复与安全重试验收
│   └── platform_fixture.py 本机无凭据 GitHub / 内网 GitLab / OpenAI 模拟服务
├── docs/               工作台部署、审查服务运行、任务详情契约与协作文档
├── GLOSSARY.md         领域术语表
└── CODING_STANDARD.md  项目编码规范
```

## 开发验证与本机无凭据烟测

日常开发、提交与生产打包验证命令（均使用本机 HTTP/HTTPS 替身，无需真实 GitHub/GitLab 令牌或在线模型密钥）：

```sh
# 1. 前端依赖安装、代码检查、格式检查与类型构建
npm --prefix web ci
npm --prefix web run lint:check
npm --prefix web run format:check
npm --prefix web run build

# 2. 后端全量单元、集成与 ArchUnit 架构规则测试
mvn -B -ntp clean test
mvn -B -ntp test

# 3. 生产单包构建与无浏览器 JAR 边界/旧库迁移/重启烟测
mvn -B -ntp -Pproduction clean package
python scripts/workbench-smoke/jar_check.py

# 4. Playwright 真实生产 JAR 浏览器端到端验收（首次执行需安装 playwright 与 chromium）
python scripts/workbench-smoke/run.py --artifacts target/workbench-smoke
python scripts/workbench-smoke/details_check.py --artifacts target/details-check
```

## 文档导航

- [代码评审工作台部署与使用说明](docs/workbench.md)
- [审查服务配置、Webhook 与编码规范修订说明](docs/review-service.md)
- [评审任务详情与失败重试契约](docs/review-job-details-spec.md)
- [本机真实 JAR 与浏览器验收指南](scripts/workbench-smoke/README.md)
- [领域术语表](GLOSSARY.md)
- [项目编码规范](CODING_STANDARD.md)
