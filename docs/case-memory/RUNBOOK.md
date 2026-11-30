# 案例记忆 V1 复验

仓库根目录运行，服务默认本机回环地址。测试使用新建的合成账号，成绩单 PDF 由脚本生成。已确认事实来自正式用途分配，证据是当前账号可读的文件或归档条目字节。在案例工作台选择“案例会话”，新建或打开会话后提问、打开依据。“确认材料用途”返回原有材料面板。

## 构建和原有回归

```powershell
$env:JAVA_HOME='D:/OmniDoc/.local/tools/zulu17.64.17-ca-jdk17.0.18-win_x64'
mvn -o -s .mvn/settings-local.xml '-Dtest=*ReviewM0*Test,*MaterialLifecycle*Test,MemoryContextBuilderTest,AgentExecutionService*Test,Conversation*Test' '-Dsurefire.failIfNoSpecifiedTests=false' package
cd web
npm ci
npm run test:baseline-state
npm run build
cd ..
```

需要 Java 17、Maven 和 Node，首次下载 Maven 依赖时去掉 -o。本机前端使用与当前 lockfile 对应的基线依赖副本，运行 node node_modules/vite/bin/vite.js build，分别以 node node_modules/vitest/vitest.mjs run --config 执行 vitest.baseline-state.config.js 和 vitest.startup.config.js。

## 隔离运行与功能门

```powershell
./scripts/evals/CaseMemoryRuntime.ps1 -Action Initialize
./scripts/evals/CaseMemoryRuntime.ps1 -Action Start -PairedEvaluation
$env:VITE_API_TARGET='http://127.0.0.1:19080'
$env:VITE_AI_TARGET='http://127.0.0.1:19083'
cd web
node --insecure-http-parser node_modules/vite/bin/vite.js --host 127.0.0.1 --port 6173 --strictPort
```

在第二个终端用 Python 3 和 Playwright 运行，需要本机安装 Edge。测试运行期间绑定 19190 的受控模型从实际 HTTP 请求中选取证据 ID。普通会话对照走原有 Agent 路径。五个 Java 服务使用 19080–19084，Compose 项目名按副本路径生成并保存在 .local/case-runtime/project-name.txt，每个新副本使用自己的数据卷；默认端口须空闲。运行器拒绝替换被占用的服务端口。数据库中模拟旧摘要、缺确认人和撤权时仅改本轮合成数据。

```powershell
python -m pip install playwright
python scripts/evals/case_memory_flow.py --restart --browser
```

成功后看 .local/case-memory-functional.json 和 .local/case-restart.json。B1 为两会话同一关系及跨范围拒读；B2 为同名替换、改用、解除、撤回与撤权；B3 为改名、无关材料、并发、旧请求及同包重启。C1 实际操作 Vue 页面并比对两次下载的 PDF 字节；C2/C3 在模型接收处检查旧标记与其他案例专属值，并检查最终回答、证据、切换案例及普通 Agent。

手工操作可在本副本停止后再次 Start 并省略 -PairedEvaluation。无本地模型时，案例回答直接列出已核验的当前关系。配置 ai.case-memory.local-model-url 可以接入本地 OpenAI 兼容 chat/completions，限定 HTTP 127.0.0.1，模型负责选择相关关系，服务端从重读的记录构造回答。配置 ai.case-memory.local-model 设置模型名称和输入窗口匹配键。表 case_memory_conversation 与案例、会话级联删除。未启用自动迁移时，在原有两个模块的表创建后执行 db/case-memory/V001__case_conversation.sql。历史分配沿不可变 materialId/sourceId 对应的挂接快照核验，来源缺证时须重新挂接当前文件并确认，缺确认人时再次保存用途。

完整 AI 模块回归可在 Initialize 之后单独运行 `pwsh -File scripts/evals/CaseMemoryRegression.ps1 -Offline`。先设置 JAVA_HOME 为 JDK 17。脚本从本次打包的 document-service JAR 提供旧解析器门所需的依赖，使用隔离服务配置并禁用外部模型。请在 Start 之前执行，避免重新打包正在运行的 JAR。

## 真实模型对照

先以 -PairedEvaluation 启动隔离服务。该配置将普通 Agent 的 glm-5 适配器与案例选择器指向同一回环评测进程。只有运行 case_memory_pair.py 时，进程才按显式 endpoint、model 和调用上限发送本轮合成数据。CASE_EVAL_KEY 可由授权配置注入。应按已批准的费用、输入和输出上限选择参数。每次生成设置 temperature=0、max_tokens=512。默认一轮三道题，每题两种独立会话，外部用量包含普通 Agent 的规划和回答。服务须返回 usage.prompt_tokens。

```powershell
python scripts/evals/case_memory_pair.py --endpoint $env:CASE_EVAL_ENDPOINT --model $env:CASE_EVAL_MODEL --max-calls $env:CASE_EVAL_MAX_CALLS --repeats 1
```

有效关系、应重新确认、无事实各一题。同一题两臂共用材料、问题和服务端记录。过期样本在两臂各自的历史中写入相同的旧确认。合成失败例、每类及总计的答对且证据有效比例、过期误用、泄漏、输入 token、模型调用数和 HTTP 回答端到端 P95 写入 .local/case-memory-paired.json。自动评分按当前要求、文件名、可下载且字节相同的证据 ID、撤回或无事实用语判断；自由文本的同义说法需结合保留的失败例复核。小样本只用于本轮对照。

停止本副本使用 ./scripts/evals/CaseMemoryRuntime.ps1 -Action Stop。该命令保留本轮合成数据与报告。
