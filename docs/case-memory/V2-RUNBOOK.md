# 案例回顾 V2 本地复跑

从本地基线 24c9dc847d483e0d354dab5953ef024c4b5abd38 创建独立克隆。所有命令在候选仓库根目录用 PowerShell 7 执行。需要 Java 17、Maven、Node、与 web/package-lock.json 匹配的 node_modules、Python 3.12 + Playwright、Edge 和 Docker Desktop。运行测试时使用空闲的 19080–19084、19190、6173 和 CaseMemoryRuntime 的依赖端口；Compose 项目名按副本路径计算，使用独立数据卷。脚本会在该隔离数据库内为合成材料短暂安装故障和延迟触发器。

### 迁移和启用

V2 使用 V1 的 ai.memory.enabled 与 ai.review-m0.persistence.enabled，两项均取 true 时记录和读取事件。自动建表跟随 ai.review-m0.persistence.schema.auto-migration.enabled。手工建表在 Review M0 和会话基础表就绪后，依次执行 ai-service/src/main/resources/db/case-memory 下的 V001 和 V002。时间线从启用后发生的写操作开始，既有分析可从原已确认结果派生提醒，既有材料当前状态继续由 V1 核验。数据库保留已读位置和分页回执。案例或会话删除时外键级联清理相关记录。

### 启动和回归

```powershell
$env:JAVA_HOME='D:/OmniDoc/.local/tools/zulu17.64.17-ca-jdk17.0.18-win_x64'
pwsh -File scripts/evals/CaseMemoryRuntime.ps1 -Action Initialize
pwsh -File scripts/evals/CaseMemoryRegression.ps1 -Offline
pwsh -File scripts/evals/CaseMemoryRuntime.ps1 -Action Start -PairedEvaluation
```

-PairedEvaluation 将 V1 对照所用 Agent 和案例选择器限定到本机合成选择器。V2 时间线、规则提醒和条目解析本地确定性执行。另开终端启动页面。

```powershell
$env:VITE_API_TARGET='http://127.0.0.1:19080'
$env:VITE_AI_TARGET='http://127.0.0.1:19083'
cd web
node --insecure-http-parser node_modules/vite/bin/vite.js --host 127.0.0.1 --port 6173 --strictPort
```

从仓库根目录依次执行三个功能门。每次创建新账号和案例。不要让两个重启门同时运行。

```powershell
python scripts/evals/case_memory_v2_flow.py
python scripts/evals/case_memory_flow.py --browser --restart
python scripts/evals/rule_impact_flow.py --base http://127.0.0.1:19080
```

V2 脚本保留 .local/v2-matrix.json、v2-restart.json 和 v2-browser.png。V1 回归沿用 .local/case-memory-functional.json。测试日志和 .local/service-runtime/runtime.env 仅限本机；运行环境文件包含隔离服务凭据。

```powershell
cd web
node node_modules/vite/bin/vite.js build
foreach ($cfg in 'vitest.baseline-state.config.js','vitest.startup.config.js','vitest.config.js','vitest.memory-contract.config.js','vitest.memory-ui.config.js') {
  node node_modules/vitest/vitest.mjs run --config $cfg
  if ($LASTEXITCODE) { throw $cfg }
}
```

在案例页选择“案例会话”，打开或新建会话，点击“回顾未读变更”。本页可逆序展示，页内追问、手工输入“第二项为什么”都按该页顺序解释。显式确认本页后可继续翻页。规则提醒独立于阅读位置，提供两版条款与原案例复审入口。
