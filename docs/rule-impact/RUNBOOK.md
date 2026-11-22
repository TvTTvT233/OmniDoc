# 规则影响分析本地复验

从本仓库根目录运行。后端使用 JDK 17、Maven、Docker Compose，前端使用 web/package-lock.json 对应的依赖。HTTP/浏览器回归需要 Python 3、Python Playwright 和本机 Microsoft Edge。浏览器跑合成账号，JWT 仅在临时浏览器上下文中使用。每次运行都会新建账号、案例和通知。

## 构建并回归

```powershell
mvn -s .mvn/settings-local.xml '-Dtest=ClauseDiffTest,*ReviewM0*Test,JdbcReviewCaseStoreTest,DocumentReadAccessControllerTest,*DocumentIndex*Test' '-Dsurefire.failIfNoSpecifiedTests=false' package
Push-Location web
npm ci
npm run build
npm run test:baseline-state
Pop-Location
```

缓存齐备时 Maven 可以加 -o。本机复验使用 D:\OmniDoc\.local\tools 下的 Zulu JDK 17、独立副本中的 web/node_modules，以及 Vite/Vitest 对应的 node 入口。

## 启动服务

先确认下列脚本的 18080–18084、23306、26379、25673、25674、29000、29001 和页面 5173 端口可用。在仓库根目录：

```powershell
$env:COMPOSE_PROJECT_NAME='omnidoc-impact-v1'
./scripts/service-evals-runtime/Runtime.ps1 -Action Initialize
./scripts/service-evals-runtime/Runtime.ps1 -Action Start -JavaPath "$env:JAVA_HOME/bin/java.exe"
$env:VITE_API_TARGET='http://127.0.0.1:18080'
$env:VITE_AI_TARGET='http://127.0.0.1:18083'
Push-Location web
node --insecure-http-parser node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5173 --strictPort
```

服务脚本启用 ai.review-m0.persistence.enabled 和 ai.review-m0.persistence.schema.auto-migration.enabled。新增两张独立表 rule_impact_analysis、rule_impact_dependency，建表 SQL 在 ai-service/src/main/resources/db/rule-impact/V001__rule_impact.sql。关闭自动迁移的部署须先运行该 DDL。没有对原件、document_version 或现有 M0 表的数据迁移。ai-service 的 document.service.url 指向文档服务，转发当前请求的 Bearer 凭证。生产数据源和部署此次未执行。

## 真实回归

在第二个终端的仓库根目录运行。--restart 针对该副本脚本启动的 AI 进程，校验同一 JAR 和测试夹具，生成独立重启证明。若服务已经就绪，直接从这里开始。

```powershell
python -m pip install playwright
python scripts/evals/rule_impact_flow.py --browser --restart
```

脚本以真实 TXT 上传建立第一版，再通过文档保存接口写第二版和第三版。甲案例使用 M0 正式快照、已过期报告、当前报告和两份 PDF；乙仅选成绩单且排除新增，丙关联另一通知，第四个案例无关联。固定版本、换账号拒绝、重复决定、过期/并发冲突、重启恢复、原文件字节及历史报告内容均有断言。浏览器从材料预审打开分析，选择两个版本、查看依据、纠正决定、保存关联、确认、跳转案例并刷新。纯后端变体另见 ClauseDiffTest。无付费模型调用。运行环境复用仓库的合成 embedding 夹具，规则差异不调用向量检索。

专项入口为 `python scripts/evals/rule_impact_flow.py --material-wording`。它上传并保存两个版本，在新版中调换条款顺序，把“须提交成绩单”和“须提交在读证明”分别改写成“……为必交材料”，同时变更其他条款的必交程度、截止日、份数、否定词和适用人群。脚本为每条规则建立一个案例，直接确认候选，并断言两案保留、五案复核；另一个未决改写必须由人工裁决。`--browser --restart` 完整流程也包含此专项。复验修复效果应新建分析，旧分析读取其生成时保存的候选和决定。

## 使用边界

每份通知支持 1–1000 个非空行、最多 12 万个 UTF-16 代码单元，行号保留原始空行造成的间隔。日期、材料、数量及措辞的自动分类是待核对建议。跨行拆段和缺少稳定标题的条款可通过人工拆分、重配或驳回。每个案例可设置一个主要通知和旧版本，用旧版行号集合及一个“包括新增条款”选项表达适用范围。重新关联前页面提示将更新该案例关联；已确认的历史分析保留当时范围。所有案例的结论都由现有手工清单和复审流程管理。

停止本副本启动的 Java 进程使用 ./scripts/service-evals-runtime/Runtime.ps1 -Action Stop，Compose 项目名为 omnidoc-impact-v1。隔离数据卷保留供复核。
