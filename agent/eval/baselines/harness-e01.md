# Harness E0 / E1 工具执行语义实验

> 本页记录原工作区冻结样本，数字不能直接归到移植后的主干。主干已有工具失败分片和视频降级策略。新测试按主干约定保留可降级视频错误和成功的兄弟结果，历史矩阵中的视频超时断言只适用于原基线。

2026-12-26 · 本地工程验证 · 未发布

对应[重构方案](../../docs/Harness优化与重构方案.md)第 3 节和 E0、E1。先在工作区原实现上跑现有测试与新增差分用例，再改生产代码。另以同一份补充报告用例对比冻结的两版。仓库包含既有未提交修改，HEAD 为 `effc1e08f1bae017966b41e5e011914dca1d79c6`，裸 HEAD 不能复原基线。

## 验证范围

生产变更前，原有 4 个相关测试类共 40 项通过。新增差分断言在旧版复现失败。补充的报告流程组在旧版独立复测为 6 项通过、1 项失败，唯一失败是视频超时时并行返回了次生错误。

新版从空构建目录编译 464 份生产源码与 222 份测试源码，指定 15 个测试类共 **131 项通过，失败、错误、跳过均为 0**。已核对 Surefire XML。矩阵在 JUnit 中计为 1 项，内部执行 920 条轨迹。独立运行与最终回归的 920 行新版记录逐字段一致，CSV 前后两栏已逐行回查运行日志。治理检查、治理脚本自测及相关文件的 git diff --check 通过。未执行全仓 verify、门控数据库集成和真实模型验证。

测试过程有两次干扰。并发启动多个测试进程时，入口等待和报告组发生超时，停止受干扰的候选进程并分开复跑后通过。一次增量编译复用了旧的报告测试类，124 项通过的中间结果未作为最终验收依据。

最终回归测试选择为 `AgentRuntimeTest,ToolSemanticsTest,NativeToolBatchTest,InputValidationRecoveryTest,CompletionRoutingTest,LoopControlTest,TransformHookTest,GovernanceArchitectureTest,FeedbackHttpWorkflowTest,FeedbackPipelineHttpTest,RepresentativeParallelHttpTest,AgentLoopTest,ModelBudgetTest,WatchdogIsolationTest,TerminalRecoveryTest`。本地冻结快照和日志位于 `agent/target/e01` 下，构建清理后会消失。主对照使用 `before-isolated.log` 与 `after-isolated.log`，报告组与最终复核使用 `report-before-isolated.log` 和 `reg-final.log`。

## 怎么读实验

[原始对照数据](harness-e01.csv)每行对应一个脚本、一种执行模式和一个种子下的前后结果。[ToolSemanticsTest](../../src/test/java/com/tianmu/agent/harness/ToolSemanticsTest.java) 直接驱动 AgentRuntime，使用真实工具目录、调用校验、工作线程、证据存储和完成策略，替换模型与远程指标查询。模式 S 为同组串行，P 为同组并行。两者保持同一模型决策和原生 ID。成功与失败都跑完后才汇总断言，旧版失败不会截掉后面的反例。

- 核心 560 条轨迹组成 280 对。7 种处理器结果 × 2 个注入位置 × 20 个种子。成功对照也重复两个位置。并行用屏障保证两个处理器确实启动，再用种子扰动延迟。种子只控制延迟，线程调度仍有随机性。
- 另外 360 条是 9 种诊断脚本 × 2 种模式 × 20 个种子。包括无指标、单指标、2/3/4 项参数拒绝、重复 ID、在线纠错、序列化恢复纠错、四项失败上限。无指标对照走宿主澄清工具，handler_starts 只计指标查询。恢复组将真实拒绝记录通过 Jackson 序列化和 ExecutionState.restore 重建，未模拟持久化重启。
- 主指标按同版本、同种子、同位置的串并行状态、错误码与脚本模型决策次数比较。诊断脚本故意在允许继续时发起澄清，所以 NEEDS_INPUT 代表到达下一轮，不能解读成报告成功。核心矩阵统计工具执行语义，报告交付由下文独立验证。
- ordered_results 保留请求顺序，`a=TOOL_CALL_TIMEOUT@1` 表示 ID 为 a、第一次执行失败。`@0` 为没有 attempt 字段。model_decisions 只计当前执行脚本，恢复组不含构造前缀的准备轮。evidence_count 计内存证据数量，不表示已对外交付。

## 主结论

**在固定 JVM 设置的复测中，同一输入对应的 280 对串并行决策，差异由 136 对降为 0 对。** 相同矩阵合计减少 120 次脚本模型决策，全部来自应终止的错误。处理器启动总数没有变化。

| 双工具案例 | 每版对数 | 旧版决策不同 | 新版决策不同 | 解释 |
|---|---:|---:|---:|---|
| 双成功 | 40 | 0 | 0 | 保留 2 份证据与调用顺序 |
| TOOL_CALL_TIMEOUT | 40 | 0 | 0 | 两种模式都返回一次受限失败和一个有效结果 |
| TOOL_TEMPORARY_ERROR | 40 | 0 | 0 | 同上，未自动重新执行 |
| VIDEO_MODEL_TIMEOUT | 40 | 40 | 0 | 旧并行继续，新版保留原始错误并停止 |
| DATE_OUT_OF_RANGE | 40 | 40 | 0 | 这里在处理器内注入，区别于执行前校验 |
| UNKNOWN_FIXTURE | 40 | 40 | 0 | 未分类错误不再默认继续 |
| FORBIDDEN | 40 | 16 | 0 | 旧并行出现 16 次 CANCELLED，新版全部 FAILED / FORBIDDEN |
| 合计 | 280 | 136（48.57%） | 0（0%） | 每版 560 条核心轨迹 |

初次复现使用未限制的测试 JVM，旧版差异为 139/280。权限错误中 18 条观察到取消，1 条取样时仍是 RUNNING。生产代码修改完成后，在已冻结的旧源码上用与新版本相同的 JVM 设置复测，改用表中 136/280 作为主对照。三类处理器异常在两轮旧版均稳定复现 120/120 对差异。这个样本故意富集失败场景，48.57% 不能外推到线上。

| 其他指标 | 旧版 | 新版 |
|---|---:|---:|
| 核心矩阵脚本模型决策总数 | 920 | 800（少 13.04%） |
| 核心矩阵指标处理器启动总数 | 1040 | 1040 |
| 核心矩阵内部有序结果列表不同 | 140/280 | 80/280 |
| 核心矩阵内部证据数量不同 | 80/280 | 80/280 |
| 重复原生 ID 被处理器前阻断 | 0/40 | 40/40 |
| 重复 ID 用例实际启动的指标处理器 | 80 | 0 |
| 拒绝批次恢复后错误触发失败上限 | 40/40 | 0/40 |
| 非法参数组不执行处理器并完整配对 | 120/120 | 120/120 |
| 第三次执行失败后无下一轮模型派发 | 40/40 | 40/40 |

**读一条反例。** 两条查询的第二条日期不合法，两个处理器都没启动，模型收到两条配对反馈。随后第一次真正执行查询时，适配器临时失败。直接执行时记作第 1 次失败。原恢复代码按两条 error_code 先记了 2 次，再遇这次失败就到 3，提前停止。新版本按同一拒绝序号只占 1 次纠错，执行失败仍为第 1 次。恢复组与在线组都能进入下一轮。

## 报告流程验证

[RepresentativeParallelHttpTest](../../src/test/java/com/tianmu/agent/feedback/RepresentativeParallelHttpTest.java) 使用正式 RunService、工具注册表、材料准备、异步调度与完成判定。两种模式使用同组 video、materials 调用。串行组仅让调度器不接受并行，实际校验批次执行调用次数。就绪或超时由替身控制。下表每格为一次完整执行，主模型调用数来自 Run 快照。

| 视频结果 | 模式 | 旧版终态 / 主模型次数 / 报告数 | 新版终态 / 主模型次数 / 报告数 |
|---|---|---|---|
| 成功 | 串行 | SUCCEEDED / 4 / 1 | SUCCEEDED / 4 / 1 |
| 成功 | 并行 | SUCCEEDED / 4 / 1 | SUCCEEDED / 4 / 1 |
| 超时 | 串行 | FAILED · VIDEO_MODEL_TIMEOUT / 3 / 0 | FAILED · VIDEO_MODEL_TIMEOUT / 3 / 0 |
| 超时 | 并行 | FAILED · MODEL_ERROR / 4 / 0 | FAILED · VIDEO_MODEL_TIMEOUT / 3 / 0 |

旧版并行把错误作为普通观察返给模型，脚本继续尝试使用缺失的视频证据，最终只留下 MODEL_ERROR。这里的具体次生错误由脚本触发，真实模型可能给出其他回应。新版在视频超时处停止并保留原因，并行路径少了一轮无效调用，串行路径没有增加调用。正例检查一次报告结果、有效 artifact_id 与原始顺序。负例检查无答案、无报告结果。每次均验证视频适配器只调用一次、仅有一个 DONE。



## 为什么改这三处

1. [AgentRuntime](../../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java) 使用同一份有序记录重建并更新进度。批次拒绝按已验证的纠错序号推进，单项拒绝消耗一次纠错。只有执行失败才累积同工具的连续失败。保留全 Run 两次纠错的上限，也保留更严格的失败上限对可发出纠错次数的限制。成功时清零连续失败，批次中间触限不会被后续成功抵消。串行结果直接返回，不再从交换列表尾部推测。
2. [ToolBatchExecutor](../../src/main/java/com/tianmu/agent/runtime/ToolBatchExecutor.java) 只把 TOOL_CALL_TIMEOUT、TOOL_TEMPORARY_ERROR 转成允许模型重新规划的错误结果。执行器不自动重试。视频推理超时无法证明服务端没执行或没计费，按方案的保守分支在两种模式下都终止。原有恢复型 Trace 用例改用明确允许的临时错误，保留其失败 span 和兄弟证据断言。视频超时现在由差分矩阵和报告用例专测。
3. [ToolDispatcher](../../src/main/java/com/tianmu/agent/tool/ToolDispatcher.java) 两条处理器路径都拒绝伪造 error_code 的普通返回，宿主生成反馈仍受变换不变量约束。原生批次在首个处理器之前检查 ID 完整、唯一和组一致。无 provider ID 的内部批次保留原有兼容行为，无 ID 时不能生成原生纠错反馈。

### 一处额外的竞态

原来一个分支抛出 FORBIDDEN 后，执行器 finally 对兄弟 Future 调用 cancel(true)。兄弟若正在 [LoopControl](../../src/main/java/com/tianmu/agent/runtime/control/LoopControl.java) 中等待适配器，会把中断解释为 SHUTDOWN 并取消整个 Run。局部错误与父级终态会竞争，前后两个快照甚至可能不在同一提交阶段。现在先丢弃无用的分支结果、移除尚未执行的排队任务，不中断兄弟等待线程。父任务终止通过已有 cancellation token 通知实际适配器。既不回收尚未退出的线程容量，也不保证远端一定停止。

### 不能由这组结果推出什么

- 有效结论一致不意味着执行轨迹完全相同。新版核心矩阵中仍有 80 对失败轨迹的内部证据条数不同。致命错误发生在第二项时，串行已经记入第一项证据，并行在父线程汇合前丢弃整批。两者都停止，均无下一次模型派发。不能把这些内部记录称为已交付证据。四项触限用例中，串行停止启动第四项，已启动的并行兄弟则保留配对。
- 仅覆盖一个失败与一个成功的核心组合。多个不同致命错误并发时，哪个错误先被观察到仍受调度影响。不承诺所有异常组合具有唯一的错误优先级。
- 使用本地脚本与内存仓库，无真实视频模型、付费 API、真实业务库、MySQL 断电恢复或费用数据。脚本决策次数的减少不能换算成线上节省比例。当前工作不包括 E2–E8。
- 本次未迁移策略快照，采用方案中的维护窗口路径。上线、回退前需要排空现有 QUEUED、RUNNING 与 WAITING_OPERATION，避免旧纠错记录在新规则下解释。若无法排空，先补版本兼容读取再部署。本地未发布。

## 如何复跑

Windows，Microsoft JDK 17.0.17，Maven 3.9.10，JUnit / Surefire 3.5.3。两版分别从独立 src 和 pom.xml 构建，共用同一依赖缓存，使用不同 Trace 目录。原始测试代码可在仓库里找到。选择已正确配置的本地 Maven 与 JDK，在仓库根目录运行以下命令。正式复测锁定 Java 参数，按顺序执行，避免并发启动测试 JVM。

```powershell
mvn -B -ntp -f agent/pom.xml "-DargLine=-Xmx384m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2" "-Dtest=ToolSemanticsTest" "-De1.seeds=20" "-De1.report=true" test
mvn -B -ntp -f agent/pom.xml "-DargLine=-Xmx384m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2" "-Dtest=RepresentativeParallelHttpTest" "-De1.report=true" test
```

已编译快照可用 `surefire:test` 单独执行。默认回归使用 2 个种子。输出 `E1,` 记录逐次轨迹，`E1REPORT,` 记录模式、是否注入超时、状态、错误、主模型调用数、报告结果条数。旧版按新版断言应失败。


### 基线指纹与适用范围

对目录按相对路径排序，文件字节中 CRLF 统一成 LF，逐文件 SHA-256。按「相对路径、一个空格、小写摘要、换行」拼接并计算 SHA-256。单文件直接取规范化内容的摘要。

| 对象 | SHA-256 |
|---|---|
| 旧版 src/main | `1e7e818114892deb44fcde54287f4abd880bd4cab1ab86218576ca46fd4b88f5` |
| 新版 src/main | `99c1f08fea58bfb4969ca6cc6355496e69e4dcb5f7c2b02c84c31af332700a64` |
| 两版 ToolSemanticsTest.java | `88a312df4b543c89b42255bf2d6e48093f0d7947c8ae80b8760e96253d4d3be2` |
| 两版 RepresentativeParallelHttpTest.java | `082914c7956fc505f449742c404e44dc1ead3b09d4d96cd19da343274ecbaeb3` |

三份生产文件以外，src/main 和 pom.xml 没有其他前后差异。最终构建输入的 src/main、src/test、pom.xml 与工作区逐项比对一致。两份实验用例完全相同，原有 NativeToolBatchTest 与 InputValidationRecoveryTest 的额外回归断言不参与主指标。主矩阵测试使用独立运行时装配和默认策略，未为它伪造生产策略哈希、模型版本或 token 计费。报告组使用 Spring Demo 配置、规则准备、真实调度与内存存储。
