# OmniDoc

[![Deterministic Evaluations](https://github.com/TvTTvT233/OmniDoc/actions/workflows/deterministic-evals.yml/badge.svg)](https://github.com/TvTTvT233/OmniDoc/actions/workflows/deterministic-evals.yml)
[![Service Flow Evaluations](https://github.com/TvTTvT233/OmniDoc/actions/workflows/service-flows.yml/badge.svg)](https://github.com/TvTTvT233/OmniDoc/actions/workflows/service-flows.yml)
![Java 17](https://img.shields.io/badge/Java-17-007396)
![Spring Boot 3.2](https://img.shields.io/badge/Spring_Boot-3.2-6DB33F)
![Spring Cloud](https://img.shields.io/badge/Spring_Cloud-2023.0-6DB33F)
![Vue 3](https://img.shields.io/badge/Vue-3.5-4FC08D)

OmniDoc 是一个基于 **Spring Cloud 微服务 + Vue 3** 构建的**通用文档智能工作台与多场景文档审查 Agent 平台**。

项目围绕真实分布式后端工程中的**跨存储一致性、可靠异步消息投递、有状态 Agent 崩溃恢复、向量引擎平滑迁移与确定性回归门禁**进行了多轮架构演进，同时承载申报材料预审（Review M0 / 规则影响分析 / 案例记忆）等确定性证据追溯场景。

---

## 系统架构概览

```mermaid
flowchart TB
    subgraph Client["Web 前端 (Vue 3 + Vite)"]
        UI_Editor["文档编辑器\n乐观版本保存 / 选区改写预览 / 幂等摘要恢复"]
        UI_Agent["Agent 工作台 & 全局助理\n结构化会话分页 / 审批确认 / 引用溯源"]
        UI_Review["材料预审工作区 & 评测中心\n双侧证据链 / 规则影响 / 基线对比面板"]
    end

    Gateway["gateway-service (:8080)\n非阻塞 JWT 鉴权 / Redis 黑名单 / Lua 令牌桶限流"]

    subgraph Services["核心微服务集群 (Spring Boot 3.2 / Spring Cloud)"]
        UserSvc["user-service (:8081)\n用户注册登录 / BCrypt / 双 Token 签发与吊销"]
        FileSvc["file-service (:8082)\nOwner-Aware 访问链 / Redis 会话流式分片合并\n对象存储写失败补偿 / 校验和完整性头"]
        DocSvc["document-service (:8084)\nMySQL 不可变版本快照 & expectedVersion CAS\n事务后 Redis Pub/Sub + SSE 协同广播 / 结构化坐标"]
        subgraph AISvc["ai-service (:8083)"]
            Outbox["可靠异步摘要引擎\nTransactional Outbox + SKIP LOCKED\nPublisher Confirm + Lease & Fencing Token"]
            AgentRT["持久化 Agent 运行时\nJDBC 任务/操作账本 / 租约与检查点\n持久预算控制 / 未知写副作用阻断"]
            RAG["双向量检索与一致性层\nGeneration 有效性门控\nbaseline / shadow / qdrant 三态路由"]
            Memory["分层记忆与场景审查引擎\nConversation Memory V1 (滚动摘要 CAS)\nReview M0 / 规则影响 / Case Memory V2"]
            MCP["MCP 协议接入层\nStreamable HTTP / 动态工具目录与白名单"]
        end
    end

    subgraph Infra["存储与中间件"]
        MySQL[("MySQL 8.0\n业务元数据 / 不可变文档快照\nOutbox 事件表 / Agent & 会话账本")]
        Redis[("Redis 7\nJWT 黑名单 & 刷新会话 / 网关 Lua 限流\n分片会话 & SSE 协同广播 / 受控 Runtime State")]
        MQ[["RabbitMQ\n异步任务唤醒 / Outbox 持久化派发\n手动 ACK & 流量削峰"]]
        MinIO[("MinIO\n原始上传材料 (非破坏性保留)\n兼容派生副本")]
        Qdrant[("Qdrant\n服务端租户 Scope 过滤\n影子流量对比 & Checkpoint 迁移")]
    end

    Client --> Gateway
    Gateway --> UserSvc
    Gateway --> FileSvc
    Gateway --> DocSvc
    Gateway --> AISvc

    DocSvc -->|OpenFeign| FileSvc
    AISvc -->|OpenFeign + Internal Token| DocSvc
    AISvc -->|OpenFeign + Internal Token| FileSvc

    Gateway --> Redis
    UserSvc --> MySQL
    UserSvc --> Redis
    FileSvc --> MySQL
    FileSvc --> Redis
    FileSvc --> MinIO
    DocSvc --> MySQL
    DocSvc --> Redis
    DocSvc --> MinIO
    AISvc --> MySQL
    AISvc --> Redis
    AISvc --> MQ
    AISvc --> Qdrant
```

---

## 核心架构演进路线

```mermaid
flowchart LR
    M1["阶段 1：底座与 MCP 扩展\n微服务拆分 + MCP Java SDK 2.0\nStreamable HTTP 动态工具发现"]
    M2["阶段 2：Qdrant 影子双写迁移\nbaseline / shadow / qdrant 三态路由\n服务端租户过滤 + Checkpoint 断点迁移"]
    M3["阶段 3：文档—索引—引用强一致\nMySQL 不可变快照 + expectedVersion CAS\n同事务失效旧索引 + PDF/DOCX 位置锚点"]
    M4["阶段 4：可靠投递与持久化状态机\nTransactional Outbox + Lease/Fencing Token\nAgent JDBC 账本/预算 + 选区非破坏性改写"]
    M5["阶段 5：分层记忆与 CI 评测门禁\n滚动摘要 Memory V1 + Case Memory V2\n30 项组件评测 & 4 条 Linux 服务旅程基线阻断"]

    M1 --> M2 --> M3 --> M4 --> M5
```

---

## 核心后端工程亮点与代码索引

| 技术领域 | 核心工程设计与解决的分布式痛点 | 关键源码与验证资产定位 |
| --- | --- | --- |
| **可靠异步投递（Outbox + Fencing）** | 针对“业务写库与发 MQ 非原子、消费者崩溃重投、慢节点脑裂覆盖”问题：采用 `UNIQUE(owner_id, request_key)` + SHA-256 载荷指纹实现严格幂等（同键异参返回 `409`）；发件箱基于 `FOR UPDATE SKIP LOCKED` 并发领取，配合 RabbitMQ `mandatory` + Publisher Confirm 与指数退避；消费端采用手动 ACK、**75s 租约（Lease）与单调递增 `execution` 代际号（Fencing Token）**，落库时校验 `execution` 与 `lease_until > NOW(3)` 防止过期 Worker 覆盖新结果 | `ai-service/.../async/SummaryJobs.java`<br>`ai-service/.../async/SummaryDelivery.java`<br>`ai-service/.../async/SummaryWorker.java`<br>`ai-service/schema/summary.sql`<br>`tools/summary/`（故障注入验证矩阵） |
| **文档—索引—引用跨层强一致** | 废弃易发生双写撕裂的“DB 元数据 + 对象存储可变正文”直写模式，改为以 **MySQL 事务为权威的不可变版本快照** + `expectedVersion` 乐观并发控制（冲突返回 `409` 并保护前端草稿）；文档更新/回溯在同一事务内使旧 RAG Generation 失效并调度新索引，历史会话引用精确绑定原版本及 PDF 页码 / DOCX 段落表格坐标，打开时动态复核当前权限与删除状态 | `document-service/.../service/impl/DocumentServiceImpl.java`<br>`document-service/.../consistency/`<br>`ai-service/.../consistency/`<br>`tools/document-migration/`（离线割接与演练） |
| **双向量后端与影子平滑迁移** | 抽象统一 `VectorBackend` 契约，封装本地 Redis+HNSW 基线并接入官方 **Qdrant gRPC Client**；支持 `baseline` / `shadow`（双读对比指标、异常隔离） / `qdrant` 三种装配模式、检索前置 `userId + knowledgeBaseId` 租户隔离过滤，以及带游标分页、Dry-run 与 Checkpoint 恢复的在线迁移服务 | `ai-service/.../rag/VectorStore.java`<br>`ai-service/.../rag/vector/contract/`<br>`ai-service/.../rag/vector/qdrant/`<br>`ai-service/.../rag/vector/migration/` |
| **持久化 Agent 状态机与副作用控制** | 建立统一任务运行协议（`/api/ai/task-runs/{runId}`）与 JDBC 任务/操作账本：数据库作为权威状态源（MQ 仅做低延迟唤醒，失败由 Poller 补偿），支持租约续期、固定计划检查点恢复、跨重试持久预算（工具次数/重试上限/绝对截止时间）；执行层按协调门面 + `AgentPlanner` + `AgentToolDispatcher` + 5 类领域 `AgentToolHandler` + 审批/记忆/合成器解耦，写操作结果不确定时标记 `OUTCOME_UNKNOWN` 停止盲目重放，破坏性操作强制绑定用户与完整参数指纹审批 | `ai-service/.../taskrun/`<br>`ai-service/.../taskrun/recovery/`<br>`ai-service/.../agent/execution/` |
| **网关防护、流式分片与事务后协同** | WebFlux 网关剥离阻塞依赖，统一清洗外部伪造身份头、收紧匿名白名单并执行单次 `typ=access` 验签 + 非阻塞 Redis `jti` 黑名单与 Lua 原子令牌桶限流；`user-service` 维护双 Token 刷新会话与登出吊销；`file-service` 以 Redis 分片会话 + MinIO `composeObject`/流式读取替代 JVM 内存拼接并对写库异常执行对象补偿删除；`document-service` 下线未闭环 OT 原型，基于 `afterCommit` Redis Pub/Sub + SSE 推送版本更新与 ZSet 在线成员 | `gateway-service/.../filter/`<br>`user-service/.../service/impl/UserServiceImpl.java`<br>`file-service/.../service/impl/FileServiceImpl.java`<br>`document-service/.../collaborate/` |
| **结构化会话记忆与确定性材料审查** | **Memory V1**：MySQL 事务顺序号分配、按 Token 预算的 `MemoryContextBuilder`、带 SHA-256 覆盖区间摘要与版本 CAS 的滚动结构化摘要、五字段分层 TTL 受控 `RuntimeState` 及 HMAC 签名分页游标；**Review M0 / 规则影响 / Case Memory V2**：非破坏性材料归档、双侧证据绑定（缺依据强制转“人工确认”）、并发写入同步与时间线回执 | `ai-service/.../memory/`<br>`ai-service/.../conversation/`<br>`ai-service/.../review/`<br>`file-service/.../service/impl/OwnerAwareFileServiceImpl.java` |
| **无密钥确定性评测与 CI 回归门禁** | 构建两套 GitHub Actions 自动化门禁：① **30 项确定性组件评测**（覆盖文档一致性、Review、Agent 恢复三大套件，校验数据集指纹并与已审核基线逐项比对阻断退化）；② **隔离 Linux 五服务真实 HTTP 旅程**（含同包进程重启恢复、产物校验和与 Linux 基线对比），全程内置密钥与敏感数据防泄漏扫描 | `.github/workflows/deterministic-evals.yml`<br>`.github/workflows/service-flows.yml`<br>`scripts/evals/` & `evals/` |

---

## 当前验证状态与边界说明

本项目严格区分“代码实现”、“自动化确定性验证”与“真实外部模型/生产环境验证”（详实记录见 [docs/PROGRESS.md](docs/PROGRESS.md)）：

| 模块 / 能力 | 当前已实现的工程范围 | 验证边界与已知限制 |
| --- | --- | --- |
| **文档版本、轻量协同与选区改写** | 不可变版本快照、`expectedVersion` 乐观并发、同事务索引失效、事务提交后 Redis Pub/Sub + SSE 实时版本广播与 ZSet 在线成员感知、DOM Range 锚点非破坏性选区改写预览 | 已下线未闭环的字符级 OT/STOMP 原型，采用“版本级 CAS + 提交后 SSE 广播”轻协同模型，不宣称毫秒级字符并发合并 |
| **网关防护、双 Token 与文件分片** | WebFlux 非阻塞单次验签、外部身份头清洗、Redis `jti` 黑名单与刷新会话吊销、Lua 原子令牌桶限流、Redis 分片会话 + MinIO `composeObject`/流式合并与写库失败对象补偿删除 | 网关 Redis 黑名单与限流在 Redis 故障时按可用性优先 Fail-Open 放行（仍强制本地签名与 `typ=access` 校验）；跨实例容量压测尚未单独执行 |
| **可靠异步投递与 Agent** | Outbox + `SKIP LOCKED` + Lease/Fencing 异步摘要、JDBC Agent 账本/租约/检查点/持久预算、统一 `TaskRun` 查询 | 不宣称跨微服务边界的分布式 `exactly-once`；`OUTCOME_UNKNOWN` 写操作需人工核对 |
| **RAG 与向量检索** | `baseline` / `shadow` / `qdrant` 三态向量路由、Generation 一致性门控、Checkpoint 迁移 | CI 与本地基线默认采用确定性测试替身，不代表真实远程 Embedding/LLM 生成质量与计费已测量 |
| **申报材料审查（Review）** | 手工规则确认、材料齐全性/命名检查、双侧证据报告、规则变更影响分析与 Case Memory V2 | 官方通知规则的自动提取仍保持 `LOCAL_ONLY` 占位；尚未覆盖完整奖学金审查 V1 全部七类维度 |
| **自动化门禁（CI）** | 30 项组件评测、隔离 Linux 四条真实 HTTP 流程（含重启恢复）、前端 Vitest 状态/契约测试、敏感信息扫描 | 新增单元测试文件更新测试目录指纹后，需按流程显式审阅接收新组件评测基线；不代表生产高并发容量压测 |

---

## 项目结构

| 目录 | 说明 | 默认端口 |
| --- | --- | --- |
| `gateway-service` | API 网关、非阻塞 JWT 鉴权、身份头防伪造与 Redis Lua 令牌桶限流 | `8080` |
| `user-service` | 用户注册登录、双 Token（Access/Refresh）签发续期与主动登出吊销 | `8081` |
| `file-service` | Redis 会话流式分片合并、写库异常对象补偿、Owner-Aware 权限链与 MinIO 存储 | `8082` |
| `ai-service` | 可靠异步摘要、模块化持久化 Agent 运行时、双向量 RAG、MCP、分层记忆与材料审查 | `8083` |
| `document-service` | 文档解析、不可变版本并发控制、事务后 Redis Pub/Sub + SSE 协同通知、结构化证据坐标与索引调度 | `8084` |
| `common` | 公共响应模型、JWT/Redis 工具与基础安全组件 | — |
| `web` | Vue 3 前端（文档编辑器、Agent 工作台、材料预审与评测中心） | `5173` |
| `evals` / `scripts` / `tools` | 确定性评测套件、隔离运行时脚本、异步摘要故障矩阵与文档离线迁移工具 | — |

---

## 快速开始

### 1. 推荐：按集成基线运行（无需外部模型 API Key 即可验证核心确定性链路）

首次在本地体验完整集成基线（含隔离端口 MySQL / Redis / RabbitMQ / MinIO、数据库迁移开关与无外部模型安全验证模式），请优先阅读并按步骤执行：

- **[集成基线运行与迁移说明（Runbook）](docs/release/BASELINE-RUNBOOK.md)**

Windows 最小初始化参考（需 JDK 17、Node.js 22+、Docker Desktop 与 PowerShell）：

```powershell
# 1. 生成本地随机凭据（保存在 Git 忽略目录 .local/baseline-runtime/runtime.env）
./scripts/baseline/Initialize-Runtime.ps1

# 2. 启动隔离基础设施（自动挂载 user / file / document / summary 初始化表结构）
docker compose --env-file .local/baseline-runtime/runtime.env -f scripts/baseline/compose.yml up -d

# 3. 构建全部后端微服务
./mvnw.cmd -s .mvn/settings-local.xml -DskipTests package

# 4. 启动前端开发服务器（默认代理至 http://localhost:8080）
cd web
npm ci
npm run dev
```

### 2. 常规本地开发启动

若使用通用开发配置（可按需在 `.env` 中接入 `DASHSCOPE_API_KEY` 或 `OPENAI_API_KEY`）：

```powershell
Copy-Item .env.example .env
# 编辑 .env 填写本地数据库/中间件密码及可选模型密钥（切勿提交 .env）
.\scripts\start-local.cmd
```

查看状态或停止本地开发服务：

```powershell
.\scripts\status-local.cmd
.\scripts\stop-local.cmd
```

### 3. 运行自动化测试与评测检查

```powershell
# 前端状态、会话契约与构建验证
cd web
npm run test:memory-contract
npm run test:memory-ui
npm run test:baseline-state
npm run build

# 敏感凭据与隐私数据静态门禁扫描（仓库根目录）
./scripts/mcp-search/assert-no-secret-leaks.ps1 -RepositoryRoot .
./scripts/review-m0/assert-no-sensitive-data.ps1 -RepositoryRoot .

# 30 项确定性业务组件评测（参见 evals/README.md）
python scripts/evals/evaluate.py run --repeats 1 --timeout 900
```

---

## 更多文档导航

- **架构与上下文**：[项目上下文与边界](docs/OMNIDOC_CONTEXT.md) · [奖学金审查 V1 需求](docs/requirements/SCHOLARSHIP_REVIEW_V1.md) · [完整进展与验收台账](docs/PROGRESS.md)
- **专项工程与验证**：[确定性评测中心说明](evals/README.md) · [异步摘要可靠投递与故障矩阵](tools/summary/README.md) · [旧版文档快照离线迁移工具](tools/document-migration/README.md) · [Agent 恢复控制验收报告](docs/task-runtime/RESULT-2026-11-02.md)
- **部署与运维**：[集群部署指南](DEPLOY.md) · [安装与使用说明](INSTALLATION_AND_USAGE.md) · [AI 服务模块说明](ai-service/README.md)
- **历史原型归档**：[早期 RabbitMQ 连通性文档（已归档）](docs/archive/RABBITMQ_IMPLEMENTATION.md)
