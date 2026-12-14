# 文本摘要投递与本地复测

## 接口和状态

`POST /api/ai/async/summarize?model=...` 接受可选的 `Idempotency-Key`。键为 1–128 个 ASCII 字母、数字或 `._:-`，区分大小写。省略键的每次调用都是独立请求。请求归属取认证身份。服务按现有模型映射确定模型代码，默认 qwen3.6-plus，maxLength 默认 200。正文保留空白和 Unicode，空白正文及非正长度返回 HTTP 400。对正文、有效长度和模型构成的 JSON 数组计算 SHA-256。重复键返回原作业当前状态，输入不一致返回 HTTP 409。

查询仍使用 `GET /api/ai/async/jobs/{jobId}`。前缀 `sum-` 表示数据库作业，按归属或管理员权限读取 MySQL。旧 UUID 使用原 Redis 查询。编辑器在当前标签页按用户和文档保存未完成的意图。提交结果未知时用原始输入和键重试，已有 jobId 时恢复轮询，重新生成使用新键。会话存储不可写时保留内存恢复能力。清除标签页存储会丢失本地恢复信息。

## 持久化和恢复

作业与初始 Outbox 事件同事务提交。MySQL 的唯一键覆盖用户和请求键。一个执行代号使用一个事件，同一事件的重复发布使用不同关联号。专用持久队列 `ai.summary.v1.queue` 绑定 `ai.exchange` 的 `ai.summary.v1`。消息仅包含事件 ID。投递器每 500 ms 扫描，每批最多 20 个事件，每次用短事务认领一个。broker 等待上限 5 秒，发布租约 15 秒。mandatory return 优先于 confirm ACK。失败退避为 1、2、4、8、16、32、60 秒，随后上限 60 秒，发布预算 12 次。第 12 次失联时下一次扫描结算耗尽状态。

摘要消费者的 prefetch 为 1，手动 ACK。执行租约 75 秒，模型连接、读取和执行等待上限分别为 5、55、60 秒。每实例最多 4 个模型线程，超过容量计入暂时失败。暂时错误和过期租约在同事务内安排下一代事件，最多执行 3 次，重试退避为 1、2 秒。模型返回普通 4xx（408、429 除外）直接失败。恢复器每秒最多处理 20 个过期租约。作业结果只在状态、执行代号、有效租约均匹配时写入。结果和投递预算耗尽状态都可通过原 ID 查询。DB 写失败使当前消息 NACK 并可重投。运行作业即使收到重复消息并 ACK，仍受租约扫描保护。

`AI_SUMMARY_CONCURRENCY` 设置单个 ai-service 实例的摘要消费者数，默认 1。设为 2 并重启后，两个消费者各自最多预取一条消息。可在 RabbitMQ 管理界面核对 `ai.summary.v1.queue` 的消费者数。每实例共用上限为 4 个线程的摘要模型执行池。

通过日志中的 job、event、attempt、execution 和更新行数关联两张表。AIOps 指标 `ai.summary.model.starts`、`ai.summary.results.committed` 与 `ai.summary.endToEnd` 分别记录启动的模型操作、成功写入的结果和端到端耗时。进程崩溃可能丢失进程内指标。最终结果以 MySQL 为准，外部调用以供应商或替身收到的请求计量。

终态至少保存 48 小时。每小时最多清理 500 条，按 finished 筛选并级联清理事件，活跃作业保留。键在实际清理后允许重新受理。旧消息只能查找已有事件，无法重建已清理作业。

## 升级与回退

1. 在应用连接的业务库执行 `ai-service/schema/summary.sql`。DDL 支持重复执行，MySQL 8 支持扫描使用的 SKIP LOCKED。新建 Compose MySQL 卷通过 init 脚本加载同一文件。已有卷须显式执行 DDL。
2. 部署带新消费者和查询路由的版本，先设置 `AI_SUMMARY_ACCEPT=false`。检查两条队列的消费者。所有对外查询节点升级完成后，再打开新受理并更新编辑器。
3. 回退以关闭新受理为第一步。继续保留升级版查询节点、投递器和消费者至新作业完成并超过查询保留期。若同时提供旧二进制，网关必须把 `/api/ai/async/jobs/sum-*` 请求交给升级版节点。使用开关回退时，同一版本可承接两类 ID。关闭节点收到有键请求时，按认证用户和原键查 MySQL；有效输入相同返回原 ID 和当前状态，输入不同返回 HTTP 409。有效未知键返回 HTTP 503，客户端可用原键和原输入重试。只有完全省略键的请求才走关闭节点的旧链路。混部时，网关还须把携带 Idempotency-Key 的摘要 POST 路由到支持此回查协议的节点。
4. 通过两表的 status、state、due、attempts、execution 和 reason 诊断失败。修复故障后，待重试事件自动补发；耗尽的作业保留终态，用户显式重新生成会获新 ID。回退不需要删除表。

## 在独立 QA 工作目录运行

需要 MySQL 8.0、RabbitMQ 3.13-management、Redis 7 镜像、Docker Compose、可运行 Maven 的 JDK 21（含 jdk.jdi）、Python 3、Node/npm 和 Chrome。下面均从仓库根目录运行。Shell 的 JAVA_HOME 指向 JDK。Maven 构建脚本默认使用已填充的离线缓存。QA 只绑定 127.0.0.1，端口见 compose.yml；应用使用 34803 和 34804，模型替身使用 34800，断点测试使用 34813。每一组必须串行运行。

```powershell
docker compose -f tools/summary/compose.yml up -d --pull never
Get-Content ai-service/schema/summary.sql | docker compose -f tools/summary/compose.yml exec -T -e MYSQL_PWD=synthetic mysql mysql -uroot summary_qa
python tools/summary/matrix.py build
Push-Location web
npm ci
npm run build
node --test src/api/*.test.mjs tests/document-version.test.mjs
Pop-Location
python tools/summary/matrix.py basic
python tools/summary/matrix.py crash
python tools/summary/matrix.py errors
python tools/summary/matrix.py browser
docker compose -f tools/summary/compose.yml stop
```

P0 单独运行。基线 SHA 为 `83f3a46eb87caf753417d5f7433abd8a8843cf2b`。在独立基线 checkout 中复制本目录的 fixture.py、compose.yml，运行 `mvn -o -pl ai-service -am package -DskipTests` 和 `python tools/summary/fixture.py`。脚本向本地模型发送合成内容，在隔离项目内短暂停止 broker。它打印 HTTP 响应、Redis 作业数变化和模型收到的请求数。

A11 用例在关闭节点完全省略请求头以生成旧消息。basic 组中的 A12-replay 检查开、关节点混部时的终态重放、冲突、未知键、跨用户隔离、Redis 新作业数与模型计数，A12-switch 另检查运行中及切回后的重放。

每组矩阵写入 `target/summary-qa/<run>.json`。rows 列依次为 jobId、状态、执行代号、结果是否存在、首次排队毫秒数、端到端毫秒数、eventId、投递状态、认领次数、最近错误。未开始或未完成的时长记为 -1。每个执行代号一条事件行，统计作业与最终结果时按 jobId 去重。模型计数是替身 HTTP 入口计数。JDI 测试在指定源码行暂停单线程，可在终止 JVM 前核对落库状态，无须向产品增加故障开关。A04 预设预算为 broker 重新启动起 120 秒，覆盖测试中本地 broker 启动、退避和 20 个短响应的消费时间。
