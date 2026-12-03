# 文档版本维护窗口迁移

适用基线是 OmniDoc 56e9ceb 的 MySQL InnoDB 表与对应的 MinIO 正文。新应用对旧表的启动检查默认开启。旧库先执行迁移，新空库由 document.sql 或服务启动初始化器创建。启动参数 document.schema.auto-migration.enabled=false 关闭自动 DDL，启动时仍以只读查询验证版本表约束。新代码与旧代码禁止同时写入。以下命令在本目录运行，环境变量通过秘密管理或本机测试环境注入。

## 环境

使用 Python 3.10+，运行 `python -m pip install -r requirements.txt`。设置 MYSQL_HOST、MYSQL_PORT、MYSQL_USER、MYSQL_PASSWORD、MYSQL_DATABASE、MINIO_ENDPOINT（host:port）、MINIO_ACCESS_KEY、MINIO_SECRET_KEY。MINIO_TLS 默认 true，本地 HTTP 显式设为 false。扫描账号只需 SELECT 与对象读取权限。apply 还需要创建、修改、写入、重命名表。集群应只执行一次维护作业。

## 停写和预检

1. 在副本运行 `python migrate.py scan`。检查返回码和逐文档报告。核对数据库版本、utf8mb4、InnoDB、max_allowed_packet、大文档容量、容量足够保留历史表的完整副本。本文工具适用仓库基线表结构。额外外键、触发器、自定义列要先评估其迁移方式。
2. 所有服务与管理工具停写，保存一致的 MySQL 全库备份（例如 mysqldump 的 single-transaction 模式，含完整 schema），独立备份 MinIO 桶、对象及历史映射。在隔离实例验证还原。不要在运行中的备份桶执行降级命令。
3. 原始对象路径严格沿用旧读取代码的 document-content/{id}.txt。核对 current metadata、旧 document.content 和同版已有快照。不存在的对象须人工查明，显式批准的空文档可重复传 --reviewed-empty DOC_ID。此标记只允许确切的 NoSuchKey。依赖不可用、NoSuchBucket、无权限、编码损坏、历史 NULL、内容超长一律阻断。空串和 NULL 要分别核查。已删除文档同样纳入核对，其缺失正文需要提供备份或人工判定。
4. 同版记录按 title、content、summary、keywords 对照。业务字段相同保留 ID 排序首项并完整留存原审计记录；不一致时报告冲突。核对基线备份后依业主提供的证据在副本完成修正。把原始行、修正映射与批准记录存档后再重新执行。未核实的历史缺口只报告数量。扫描不写入数据库或 MinIO。
5. 下列表名为工具保留，首次启动前确认不存在其他业务的同名对象。od_version_v2_stage 是新版本暂存表，od_version_v1_archive 保存旧版原始表，od_version_cutover 保存切换时的表校验值。

## 切换与验证

运行 `python migrate.py apply --confirm-database DATABASE`，DATABASE 填写目标库名。先在暂存表逐文档提交，每个文档中断后可重放。重跑会重核来源并替换该文档的暂存数据，不依赖陈旧的检查点。至少一个未决问题会阻止换表。成功后 RENAME TABLE 将旧表与新表一次切换。命令不写入 MinIO 或 document。当前版本缺失时用已核实的旧对象补齐快照，创建人保留 NULL 表示无法从旧库判定。旧版历史 ID 保留在归档表，支持按 document_id 与 version_number 查询全部来源。完成后的 apply 重跑只报告已迁移。

保留初次扫描、暂存、换表结果和备份。用新连接核对版本唯一性、head JOIN、正文哈希、已删除状态，启动新应用并验收详情、权限与版本列表。在只读验收通过后开放新写入。暂存与归档表保留至恢复期结束。

## 回退与新写入保全

停写所有服务。未开放新写入时运行 `python migrate.py rollback --confirm-database DATABASE`。工具重新计算两张核心表的哈希并在匹配后原子换回旧版表。原始对象从未改写，旧应用可重新读取。全库回滚前还应核对访问控制等其他表与备份的差异。

若 document 或版本表已变更，rollback 拒绝操作。先备份当前全库（含归档、所有新增快照）及对象。在独立 MySQL 与独立 MinIO 恢复全套备份，核对表哈希和行数。在已恢复的副本运行 `python migrate.py downgrade-clone --confirm-database CLONED_DB --confirm-cloned-store CLONED_ENDPOINT`。工具从现存快照逐篇回填旧对象路径，逐字节读回核对，并调整副本版本表允许旧代码保存同版之前的记录。完整恢复的桶还能保留原始上传文件。旧服务支持读取和保存后才可规划切换。原实例与备份仍保留所有新增数据。禁止用旧程序直接连新表写入。

## 隔离演练

`python test_rehearsal.py` 在指定测试服务器新建 migration_ 前缀的随机库及桶，模拟部分迁移失败、修正重跑、数据库拒绝重复版本、原表替换、换回原表与存在新写入时的副本降级。打印演练库和桶名供复核。需要额外的创建库和桶权限。测试仅修改本次新建的对象。


`python test_legacy_http.py` 进行 A12 与 A09 的 HTTP 演练。额外配置 LEGACY_DOC_JAR、UPDATED_DOC_JAR、QA_JAVA 和测试用 OMNIDOC_JWT_SECRET。使用独立的可执行 jar 副本，并确保数据库与对象存储授权只面向测试资源。脚本启动旧服务创建文档，回退后通过旧 API 读取并再次保存。然后用新版 API 在 MinIO 不可达时读取、保存并恢复。确认普通回退被拒绝后，它将整套库复制到隔离副本，生成副本桶并执行降级，再启动旧 API 检查并保存最新版。每次 HTTP 服务使用动态空闲端口，启动日志留在系统临时目录。
