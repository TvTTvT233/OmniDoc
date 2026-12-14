# Linux服务流程基线审核（2026-12-14）

审核者：codex-root。来源为合并候选推送 `main` 后实际 GitHub Actions Linux 运行的安全产物，不是本地执行，不伪造本地 receipt，也不覆盖历史基线。

- 提交：`5b33484995f7ac1bada2f77e77926e0c28d1217a`，工作区 `dirty=false`。
- GitHub 运行：`49310083008`（`Service flow evaluations`）；除旧 11-20 基线契约指纹不匹配外，依赖初始化、构建、五服务严格就绪、四条真实 HTTP 旅程、安全报告校验、产物上传与清理均 `success`。
- 契约变更来源：`019910b81dac6de39f42e0f94f15ef8f3d524920` 修改了 `ServiceFlowEvaluationApplication.java`，使 `contract.digest` 由 `7a15c8e97e459c7c785eca5d4d0119f58686732f7a44cb8be772f40ea22e4c07` 更新为 `236624b684a43f43cde4cf33e316dbf340187be417c753574160d95a7c5f1bb5`。
- 产物：`16765122710`，`service-flows-49310083008-1`。
- ZIP SHA-256：`aa56e2830b87aeb5ab77cbf8ddc7cf72e1ecac190bb5388a39af5a80ad30c5d4`，与 GitHub API 记录的 `digest` 完全一致。
- ZIP 仅含 `report.json`；`service_report.validate` 严格 schema 校验通过；报告 `commit` 与运行提交一致；`contract` 源码摘要与当前工作树一致，`runnerOs=Linux`。
- 业务 `runId`：`20261214T145237Z-65db9a56`；4/4 流程（`document`、`review`、`isolation`、`restart`）、共 26 个检查项全部 `PASS`（`gate=PASS`）。外部模型禁用，Embedding 明确为测试替身，`usage=null`。

在上述来源和内容独立核对后，按不可变基线格式独占新建 `evals/service-baselines/service-flows-linux-20261214.json`，保留旧基线 `service-flows-linux-20261120.json` 与 Windows 基线不变，并将 `.github/workflows/service-flows.yml` 指向新基线。
