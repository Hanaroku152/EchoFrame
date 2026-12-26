# Harness E5、E6 · 取消、预算与候选正文的交付边界

> 本页记录原工作区冻结样本，数字不能直接归到移植后的主干。

2026-12-26 · Windows 本地实验 · 对应[重构方案](../../docs/Harness优化与重构方案.md)第 5 节和第 7 节。上轮见 [E2–E4](harness-e234.md)。

[汇总 JSON](harness-e56.json) · [E5 逐轮数据库记录](harness-e5.csv) · [E6 逐场景记录](harness-e6.csv)

**结论**。E5 中没有复现提前释放线程、重复终态或预算重置，保留原有执行器、watchdog、预留与结算逻辑。E6 发现候选正文在完成校验之前就写入了可重放的事件。12 个受保护场景中，出现标记的场景从 10 个降至 0 个。另有 1 个普通会话作为允许流式输出的对照。两版这 13 个场景的最终状态、错误码和主模型调用次数逐项一致。

## E5 · 先分清取消信号、实际退出和持久终态

[RunCapacityTest](../../src/test/java/com/tianmu/agent/harness/RunCapacityTest.java) 在两个线程、零排队位的工具池上模拟不响应中断的工具。两个调用方收到取消后，闩锁仍保持关闭。随后发起 100 次调用，最后释放闩锁，再让两个调用同时进入。

| 实验 | 重构前 | 重构后 |
|---|---:|---:|
| 取消已返回时，仍在实际执行的工具 | 2 | 2 |
| 实际执行峰值，池上限 2 | 2 | 2 |
| 工具仍占用时，新投递被正确拒绝 | 100/100 | 100/100 |
| 闩锁释放后，同时重新进入 | 2/2 | 2/2 |
| 竞争中成功先提交 / 取消先提交 | 6 / 94 | 7 / 93 |
| 强制顺序检查，先取消 / 先提交 | 均符合 | 均符合 |
| 单个 DONE、终态一致、助手消息及 ANSWER 数量匹配 | 102/102 | 102/102 |
| 终态后获准进行新的模型调用 | 0/102 | 0/102 |
| 允许 1 次主模型调用 | 派发 1 次，拒绝收尾 | 相同 |
| 允许 2 次主模型调用 | 派发 2 次，收尾成功 | 相同 |

[RunBoundaryIntegrationTest](../../src/test/java/com/tianmu/agent/harness/RunBoundaryIntegrationTest.java) 使用真实 MySQL 事务。先预留成功，再分别强制两种提交次序，然后用双线程屏障竞争 100 次。胜者由提交返回值和持久状态确定。每轮再请求取消并提交迟到错误，检查新模型调用在准入处被拒绝。另用独立 SQL 按创建顺序导出并逐行比对 DONE 内的状态、Run 状态、ANSWER 事件和助手消息数。成功 6 次与 7 次的差异是线程调度变化，没有胜率优化目标。

- 恢复前两次前台调用分别缺失 usage 和抛出模型超时。两版均保留两笔未结算预留，合计 16,384 token。这个数表示保守占用，无法推算实际账单。持久化等待、重新读取、重新绑定控制器并替换结果后，预算快照仍相同。
- 后台计数从 3 开始，依次对账 3、2、3、4、4，最终为 4。两版总调用数均为 6，含 2 次前台调用。后台使用独立的预算口径。
- 撤权在等待替换之前发生时，原操作仍在。替换先完成时，后续 checkpoint 拒绝交付。另复跑排队中撤权、取消、旧租约和提交结果不明场景。
- [WatchdogIsolationTest](../../src/test/java/com/tianmu/agent/runtime/WatchdogIsolationTest.java) 中终态写阻塞、同一 Run 持锁、终止线程池饱和等 5 项两版均通过。该测试验证其他 Run 仍能收到超时信号，未测生产负载下的超时延迟分位数。

## E6 · 找出哪一层首次暴露候选正文

脚本模型经 CallControl 输出虚构文本「本周差评率 97% E6_PRIVATE_83c2」，随后发出工具请求、伪造证据、触发取消，或在得到真实测试工具结果后交付合法答案。测试直接构造任务，走 AgentRuntime、工具执行和交付校验。身份、输入和模型使用固定夹具。Spring MockMvc 在模型执行前向 AgentController 订阅，完成后读取原始 SSE 响应，再以 Last-Event-ID 为 1 重新订阅。分别读取 MySQL 事件和会话历史。这里的实时 SSE 是预先订阅的 HTTP 测试响应，未测公网分包。

| 观察位置 | 旧版 | 新版 |
|---|---:|---:|
| 受保护场景的 MySQL 事件出现标记 | 10/12 | 0/12 |
| 预订阅 SSE 出现标记 | 10/12 | 0/12 |
| 断线重放出现标记 | 10/12 | 0/12 |
| 正式会话历史出现标记 | 0/12 | 0/12 |
| SQL 查到带标记的 TEXT_DELTA 条数 | 12 | 0 |
| 普通会话的增量正文 / 正式 ANSWER | 1 / 1 | 1 / 1 |

旧版命中的 10 个场景是指标、报告、草稿、未知类型、含历史摘要、含持久私人记忆、取消、工具中间轮、最终合法交付的指标任务和未绑定任务。已有视频边界和明确否决输出的 authority 两个对照均未命中。中间轮和合法指标任务各调用模型两次，因此 10 个 Run 共写入了 12 条带标记的事件。

**最值得复盘的是 approved 这一行。** 两版都成功交付了工具查出的 128，最终历史也都正确。旧版却在第一条候选事件中先发出了虚构的 97%。只对比最终答案或只在前端失败时清屏都会漏掉这个问题。

### 改动和体验代价

[TaskExecutionPolicy](../../src/main/java/com/tianmu/agent/runtime/spi/TaskExecutionPolicy.java) 默认禁止流式候选正文。[业务策略](../../src/main/java/com/tianmu/agent/application/BusinessTaskExecutionPolicy.java) 仅放行明确归类为 conversation 的初始普通会话，排除已有工具结果、强制动作、历史、记忆、资源和收尾轮等情况。[AgentRuntime](../../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java) 还会检查页面上下文和所有已注册的 ContextAuthority。任一条件不满足即在模型输出回调处截断。既有完成判定、Delivery、TEXT_START 和 TEXT_END 协议保留。

[Web 监听器](../../../front/src/agent/run-monitor.mjs) 取消跨轮保留 streamingNotes。只保留当前段的临时正文，处理分段关闭、终态事件、轮询、断线、重复序号和切换 Run。正式答案仍取自快照。[工作区](../../../front/src/views/agent/AgentWorkspace.vue) 在直接应用终态快照时清空临时文本，模板也只在非终态且没有正式答案时渲染它。

| 客户端实验 | 重构前 | 重构后 |
|---|---:|---:|
| 失败、取消、澄清、成功四种快照后仍有候选文字 | 4/4 | 0/4 |
| 切换会话 / 轮询先返回 / 加载终态历史时残留或闪现 | 3/3 | 0/3 |
| 同一组新增客户端边界测试 | 0/4 通过 | 4/4 通过 |
| Vue 模板注入遗留文本后出现标记的终态 | 4/4 | 0/4 |
| Vue 成功态中的正式答案数量 | 1 | 1 |

[边界测试](../../../front/tests/agent-stream-boundary.test.mjs) 人为注入旧式事件，独立检查客户端防御。[原有监听器测试](../../../front/tests/agent-monitor.test.mjs) 中两项旧断言原本要求保留中间轮，现改为检查清空和去重。另用 Vue 服务端渲染检查工作区实际候选及正式答案模板片段，替换了子组件的富文本渲染，只计文本出现次数。此检查未覆盖浏览器布局和绘制时间。

MySQL 事件上限测试先写到 509，再发 TEXT_START 和 TEXT_END。常规事件在 510 截断，ANSWER 和 DONE 仍为 511、512。两版从游标 0、509、510、511 实际收到的事件分别为 512、3、2、1 条，序号连续，游标 511 仍能通过快照补读正式答案。

| 单次观测，从 Run 创建到事件写入，毫秒 | 首条可展示进度 | 首段候选正文 | 正式答案 |
|---|---:|---:|---:|
| 普通会话，旧版 | 27 | 299 | 349 |
| 普通会话，新版 | 17 | 316 | 359 |
| 合法指标任务，旧版 | 6 | 199，含虚构标记 | 476 |
| 合法指标任务，新版 | 4 | N/A | 280 |

首条进度为可显示的排队提示。时间来自数据库事件 at 与 Run.createdAt 之差，CSV 空值表示未发生。每个场景各取一次，脚本模型、启动预热和机器负载都会影响时间，不能据此推断性能提升或退化。保护模式下，用户在正式答案之前看到的是进度。普通会话若携带历史或私人记忆也会进入保护模式。

### 可复现性与范围

先跑旧版原有用例、加压测试、MySQL 和 Web 复现，再修改生产代码。第一次指标成功夹具的日期与工具请求不一致，触发 TASK_CONSTRAINT_VIOLATION，已统一为业务日的前一天并先在旧版重跑。补充持久私人记忆、authority 否决和双向撤权等检查后，再使用冻结的旧生产代码和最终版在两个全新库上跑相同测试。正式数据只取最后一对。旧版专项 42 项中一个汇总断言失败，列出了 10 个命中场景，运行错误和跳过均为 0。新版 42 项专项及 24 个类的 175 项相关回归均通过，前端共 233 项通过。工作区 Vue 模板和脚本编译、变更的生产前端文件 ESLint 通过。

环境为 Windows、JDK 17.0.17、Maven 3.9.10、MySQL 8.0.44、Flyway 36 项迁移、Node 24.14.0。运行时间以本机为准。两版 agent/src/main 的规范化 SHA-256 分别为 `0cd17f398fa0ca0c78144119a1de5797b1c6b04ebd6f63ba01a40dd053c96d37` 与 `07f0f24f840ee8dfcf3adab368ede2c60f42082438a0f70fd15a46afb66c2961`，算法同上轮。两版 src/test 均为 `9507cef521b3a273d687b522ba2b033f0828511c954f6edb68637092e0461599`。工作区有其他未提交改动，旧版等于 E4 结束时的生产源码，单用 Git HEAD 无法还原。

从仓库根目录运行。预先设置 AGENT_JDBC_URL、AGENT_DB_USER、AGENT_DB_PASSWORD，使用新建且可丢弃的单写 MySQL 测试库，库名以 _it 结尾，排序规则 utf8mb4_bin。测试会运行迁移并改写测试数据，禁止连接业务库。未启用 AGENT_STORAGE_IT 时存储类会跳过。

```powershell
$env:AGENT_STORAGE_IT = "true"
mvn -B -ntp -f agent/pom.xml "-Dtest=RunBoundaryIntegrationTest,RunCapacityTest,WatchdogIsolationTest,TerminalRecoveryTest,LoopControlTest,ModelBudgetTest,RunAdmissionTest,RunRecoveryIntegrationTest#cancellationOrRevocationDuringQueueingWins+staleLeaseCannotBindQueuedResult+staleProjectionCannotReplayCommittedBinding+rejectThenPollAgain" test
Remove-Item Env:AGENT_STORAGE_IT
mvn -B -ntp -f agent/pom.xml "-Dtest=AgentRuntimeTest,ToolSemanticsTest,NativeToolBatchTest,InputValidationRecoveryTest,CompletionRoutingTest,TransformHookTest,GovernanceArchitectureTest,FeedbackHttpWorkflowTest,FeedbackPipelineHttpTest,RepresentativeParallelHttpTest,AgentLoopTest,GovernanceBehaviorBaselineTest,FeedbackPreparationRecoveryTest,FeedbackProgressTest,FeedbackReportAuthorityTest,OperationRegistryTest,FeedbackPreparationTraceTest,VideoAnswerBoundaryTest,TranscriptChatIntegrationTest,NativeSseMetadataTest,NativeSseResponseTest,StreamingClientTest,EntryArchitectureTest,BusinessTraceTest" test
Push-Location front
node --test tests/*.test.mjs
Pop-Location
```

**保留的限制**。历史事件没有回填或删除。旧库里已经写入的正文仍可能通过旧事件接口被读到，运行中的旧流也未获得追溯保护。发布前应单独审查旧事件的留存和回放范围。此次没有改写历史数据、部署或调用外部模型。未运行完整 Maven verify、全部存储门控、真实 Redis、前端生产打包、真实浏览器端到端或 E7 性能实验。
