# DokiTV Harness 优化与重构方案

2026-12-26 · 设计提案 · 未实施、未压测、未发布

评审对象为 DokiTV 工作区源码，HEAD 为 `effc1e0`，包含未提交变更。行号按评审时的工作区定位，仅凭该提交不能复原实验基线。现行规范以[技术设计第 16 节](Agent架构与工程治理技术设计.md)、[开发与维护规范](开发与维护规范.md)和[运维与验收手册](运维与验收手册.md)为准。下文的优先级、验收数字与目标行为都是建议。文中区分了源码可见的行为、需故障注入验证的风险、需测量的性能假设。

## 1. 先把一个用户承诺讲清楚

演示用例选定为创作者在桌面端要求「分析这个视频的评论和弹幕，结合视频内容生成反馈报告」。用户重复点击、视频分析超时、材料异步就绪、服务重启、权限变化时，都应该能解释这一次请求花了多少成本，哪份报告可信，为什么继续、等待或失败。

**首选改造是统一同一组工具的执行结论。** 用完全相同的模型决策和工具返回值，只改变串行与并行调度。如果最终报告的必需证据、是否允许后续模型调用、失败原因或纠错次数变了，说明调度策略影响了业务正确性。这个问题可以低成本复现、有明确的对照组，也能直接检验 Harness 的价值。

**优先顺序**为固定基线 → 统一失败和结算 → 修复满载重试、等待扫描与交接 → 收紧可见输出 → 删除重复路径。最后才根据测量决定是否优化 Hook、策略哈希和 SQL。若发现未授权内容已通过事件流外发，立即优先阻断。首轮完成前四项即可做面试演示。后两项允许凭证据放弃。

不新增用户功能、移动端适配、第二套 Agent 框架、通用工作流引擎、自动重试队列、自治评审 Agent 或可配置规则平台。保持模型、提示词、选材算法、报告模板与记忆算法不变，避免无法归因。

### 当前主链与责任

| 环节 | 源码位置与当前行为 | 重构后谁负责 |
|---|---|---|
| 请求与准备 | [RunService.create](../src/main/java/com/tianmu/agent/runtime/RunService.java#L58) 创建并投递。[RequestOrchestrator](../src/main/java/com/tianmu/agent/runtime/RequestOrchestrator.java#L33) 校验策略并分流 DIRECT、FAQ、CLARIFY、HARNESS | 保留单一正式入口。准备层决定走哪条路径，循环只处理已准备的任务 |
| 模型与工具 | [AgentLoop.run](../src/main/java/com/tianmu/agent/runtime/loop/AgentLoop.java#L49) 先尝试结算，再推进回合。[AgentRuntime](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L163) 管理上下文、模型调用和工具执行 | 循环决定下一步，宿主管副作用，工具分发器管准入，执行器管调度 |
| 异步操作 | [RunState.waitFor](../src/main/java/com/tianmu/agent/runtime/RunState.java#L173) 保存等待快照，[OperationDispatcher](../src/main/java/com/tianmu/agent/runtime/OperationDispatcher.java#L11) 轮询本进程已登记的等待项，[FeedbackOperationCoordinator](../src/main/java/com/tianmu/agent/application/FeedbackOperationCoordinator.java#L98) 复用或保存报告 | 业务层认领真实产物，运行时只接管对得上的操作和结果 |
| 完成判定 | [BusinessCompletionEvaluator](../src/main/java/com/tianmu/agent/application/BusinessCompletionEvaluator.java#L27) 检查待完成操作、完成权和要求。[FeedbackReportAuthority](../src/main/java/com/tianmu/agent/application/FeedbackReportAuthority.java#L48) 回查报告 | 模型只能提案。报告必须有归属匹配、当前可读、与任务证据绑定的真实回执 |
| 交付 | [DeliveryService](../src/main/java/com/tianmu/agent/application/DeliveryService.java#L90) 校验证据、记忆来源和链接。[RunState](../src/main/java/com/tianmu/agent/runtime/RunState.java#L317) 管理终态预留。[MySQL 终态事务](../src/main/java/com/tianmu/agent/adapters/storage/MysqlRunRepository.java#L263) 固化状态、历史及事件 | 沿用已有交付链。任何提早结束、恢复直交或降级都不能自行写成功 |

### 五个可证伪的约束

1. **结论与调度解耦。** 输入、有效策略、各工具结果相同，串并行应给出相同的业务决策。已发出的外部请求数量可能不同，必须单独记录。
2. **继续对话前协议完整。** 每个原生调用 ID 在同组内唯一，进入下一模型请求前都有且只有一个对应结果，顺序按请求排列。致命中止后绝不把残缺的一组发回模型。
3. **可信交付。** 缺必需证据、伪造报告链接、来源失效、取消先胜、租约过期时，成功交付数为零。可见的进度不承担事实证明。
4. **有限恢复。** 已持久化的 WAITING_OPERATION 可以续接。一般 RUNNING 崩溃沿用 RUNNER_LOST，不自动重放具有外部副作用的工作。
5. **分开计算三种次数。** 数据库逻辑终态最多一次。SSE 断线重连允许重传，客户端按事件游标去重。模型计费和外部写入需独立的幂等证据，不能从单个 DONE 推出只执行过一次。

## 2. 取舍清单

| 决策 | 对象 | 具体处理与停止条件 |
|---|---|---|
| 保留 | 冻结策略、PreparedTask、上下文准入、恢复再验 | 保留模型版本、任务约束、权限与来源复查。策略决定执行方式，实时授权决定现在还可否执行 |
| 保留 | CompletionEvaluator、ArtifactAuthority、Delivery、终态预留与提交 | 各自回答「够不够」「真不真」「现在能否展示」「谁有权提交」。不因为都叫校验就合并 |
| 保留 | [ExecutionState](../src/main/java/com/tianmu/agent/runtime/ExecutionState.java#L58)、原生 ID、分支隔离、等待快照 | 保留不可变记录、结果替换校验和保存失败回滚。Trace、缓存、模型上下文都不能代替权威存储 |
| 保留 | [LoopControl](../src/main/java/com/tianmu/agent/runtime/control/LoopControl.java#L38)、[ModelBudget](../src/main/java/com/tianmu/agent/runtime/control/ModelBudget.java#L36)、真实 worker 限流 | 计时器和阻塞写入分离。用量缺失保留预占。取消信号不能释放仍在工作的线程容量 |
| 合并 | 串行异常分支、并行 fatal 清单、恢复计数 | 用同一组显式判断和同一套有序计数替代三处推断，见第 3 节 |
| 简化 | AgentLoop 的嵌套 Predicate、AgentRuntime 的多重职责 | 先去掉内层结算回调。外层保留回合 span 与异常边界。复用现有完成决策，见第 6 节 |
| 删除 | 两套错误默认值、两份累计规则、确认无调用的直连入口 | 等价测试通过后同批删除。测试需要的便捷装配移至测试目录，删除前扫描全仓、脚本与外部接入文档 |
| 有条件删除 | 工具账本的 replay 读取分支、仅测试调用的旧控制方法 | 必须同时证明生产不可达、无兼容读取要求、回放测试有替代。保留审计记录和存储结构 |
| 按测量简化 | Hook 空链、重复策略校验、相邻 checkpoint | 仅在收益超过噪声且安全与语义等价时改。禁止直接关掉脱敏、限长、取消检查或权限检查 |
| 暂缓 | 通用崩溃重放、任意断点续跑、新状态表、全局去锁 | 当前只需要报告流程的可解释恢复。没有外部幂等契约和负载证据时，复杂度与风险超过收益 |

## 3. 第一批改动 · 统一工具错误和结算

### 3.1 先用一条失败轨迹写出旧行为

[串行 executeTool](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L391) 只对处理器执行前的特定校验失败提供纠错，捕获工具异常后只放行 `TOOL_CALL_TIMEOUT` 和 `TOOL_TEMPORARY_ERROR`。串行批次也会走该方法。[并行执行器](../src/main/java/com/tianmu/agent/runtime/ToolBatchExecutor.java#L52) 则将未列入 fatal 清单的 AgentException 变成工具结果，即使 `retryable=false` 也可能继续。

取同一个合法双调用批次，A 抛 `VIDEO_MODEL_TIMEOUT`，B 返回可用证据。串行 A 在前会直接退出，B 可能没启动。并行路径可以得到 A 的错误结果和 B 的成功结果。[现有并行用例](../src/test/java/com/tianmu/agent/harness/NativeToolBatchTest.java#L320) 用指标工具模拟了该异常，可直接扩成配对实验。[视频客户端](../src/main/java/com/tianmu/agent/video/VideoModelClient.java#L124) 存在该错误码。现有用例只证明执行器的分支行为，真实报告能否完成还要经过任务约束、证据与交付校验。

**实验必须区分两件事。** 第一组用合法指标双调用验证执行器语义。第二组用真实注册表允许的材料准备与视频工具组合验证产品结果。若某策略不允许该组合，保留拒绝断言，不能为跑实验放宽准入。

### 3.2 先定行为，再动类

将错误决策收敛成一个包内纯函数或沿用现有等价入口。输入为发生阶段、已知错误码、是否进入处理器。输出只描述中止、纠错、返回受限失败三种处置和既有 retryable 字段。业务必需性继续由任务和完成策略判定。禁止在通用运行时维护业务工具名列表。

| 输入 | 建议处置 | 允许模型看到什么 | 自动重新执行 |
|---|---|---|---|
| 合法且已暴露的调用，执行前 schema 不合格或可纠正的组准入拒绝 | 处理器 0 次。整组配对，扣 1 次纠错。维持每 Run 最多 2 次的现有限制 | 限长的字段路径、错误码、执行前标记与纠错序号 | 否。下一轮由模型改参 |
| 身份重复、未授权、变换篡改 ID、非法证据、存储损坏、租约失效、取消、硬预算耗尽 | 立即停止。尽力取消在途分支，禁止合并迟到结果，保留原始受控错误分类 | 不向模型续发残缺组，用户只见安全错误 | 否 |
| 已声明的短暂工具错误 | 计一次执行失败，在预算内返回受限结果。仅当操作语义允许再次发起时可标 retryable | 错误码、尝试序号与重试许可，不带堆栈 | 否。retryable 不是执行指令 |
| 视频模型超时，外部请求是否完成未知 | 目标为两种模式都保留有效兄弟结果，标记该项不可自动重试。必需项缺失且无合规替代则以原因为依据失败 | 只有任务允许继续且能限制重复调用时才返回受限错误 | 否。未能阻止等价付费请求前，两条路径均先安全中止 |
| 日期越界等领域校验 | 明确发生阶段。仅执行前且有可修复字段的校验进入纠错。处理器内抛错默认终止 | 安全的纠错提示或受控终止，无业务原始异常文本 | 否 |
| 未识别异常、来源不明的错误结果 | 默认终止并记录阶段，新增错误码须配契约测试 | 不把未知错误解释为可继续 | 否 |

实施前从工具实现、业务校验、适配器和现有测试导出实际错误码表，标注来源与已发布行为。上表是初始决策，尤其要评审并行路径原本可继续的错误。对外不新增错误码就能表达时沿用旧码。业务错误的补充分类放在已有业务策略边界，通用层默认拒绝未知项。对执行结果未知的付费操作，若允许继续，必须在实际派发前按已归一化的操作身份检查，覆盖改写参数、换 providerCallId、暂停后恢复三种情况。无法证明等价性时采用表中的保守处置。

### 3.3 具体改法

1. **保留两次有意义的准入。** [ToolDispatcher.checkBatch](../src/main/java/com/tianmu/agent/tool/ToolDispatcher.java#L106) 先核对原始调用、2–4 个独立成员、共享挂起限制和模型可见集合。PRE_TOOL 和 TOOL_CALL 变换后再校验实际调用、组 ID、权限、已成功调用去重、并行资格。抽取两处相同的纯判断，不删第二道检查。变换造成非法参数要归责变换，禁止让模型替宿主消耗纠错。
2. **调度只决定怎么跑。** [ToolBatchExecutor](../src/main/java/com/tianmu/agent/runtime/ToolBatchExecutor.java#L65) 保留有界投递、分支隔离、乱序完成和真实退出信号。沿用现有 Result 与 ToolResult。串行处理器和并行分支引用相同处置函数，删掉相互独立的默认分支。串行不强套分支对象，串行已经发生的外部副作用不能靠撤销内存记录回滚。
3. **按原调用次序结算一次。** 在 [AgentRuntime.executeBatch](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L268) 汇合可继续的结果，按 callIndex 执行既有变换、校验、成功分支证据合并、Hook、账本完成与 observe。把串行从「读取 exchanges 最后一条猜结果」改成显式使用本次已准入的结果。单调度入口负责每项仅记一次。遇致命错误不进入新模型轮。校验失败不得提交该分支，也不得把已落库的兄弟副作用假装成未发生。
4. **保留并行分支的权限差异。** [ToolDispatcher.Branch](../src/main/java/com/tianmu/agent/tool/ToolDispatcher.java#L140) 与宿主上下文只共享参数、能力和结果不变量。分支不能得到完整宿主写权限。`read_result` 的动态限制要保留。`parallelSubmission` 允许提交材料准备，分支可能先返回 PENDING，后台工作也可能已经开始。测试比较最终证据与任务结论，单独记录中间等待次数。
5. **把在线与恢复计数放到同一处。** [HostedLoop.begin](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L145) 目前对任意 error_code 先记一次失败。对照[整批拒绝](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L272)与[单次拒绝](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L393)，前者在线只扣纠错，后者还会记工具失败。建议新版本统一成执行前拒绝只扣纠错，已执行失败才计连续失败。上线前单列此行为变化，不能以「纯重构」名义修改已挂起任务。
6. **保持停止条件。** 按有序 exchange 逐项累计同一工具的连续失败，成功清零，切换工具重新计数。中间一旦触及冻结策略上限，即使同批后续有成功也不能冲掉已触发的停止原因。整组拒绝按 providerGroupId 与合法 correction 序号计一次，重建时同样处理。PENDING 与最终替换不得重复记账。保留现有无进展、轮次、调用数和总截止时间限制。

**最小回归样例**。同一组三项都因一个非法参数被拒，随后一次合法调用挂起，恢复后再发生一次单项参数拒绝。两条轨迹的纠错累计都应为 2，处理器前校验对连续执行失败的贡献为 0。第三次纠错应停止。另测已经连续失败两次的工具在双调用组第一项再失败、第二项成功，默认上限为 3 时必须停止。测试要覆盖跨轮同名、不同参数、换工具和乱序完成。

**版本处理**。优先在维护窗口排空旧执行再切换，尤其是已 WAITING 的任务。不能排空时，沿现有冻结策略兼容机制区分旧新语义，旧任务用旧解释直至结束。不从全局热配置推断历史语义，不用新算法重算旧账。若现有快照无法区分版本，又没有兼容读取实现，禁止混跑。

## 4. 第二批改动 · 请求重试与报告恢复

### 4.1 满载时仍能找回原请求

[RunService.create](../src/main/java/com/tianmu/agent/runtime/RunService.java#L69) 在仓库查重前检查本进程 200 个活动 Run 上限。[内存仓库](../src/main/java/com/tianmu/agent/adapters/storage/MemoryRunRepository.java#L33) 又在幂等查找前按含保留终态的总数限流。[MySQL 仓库](../src/main/java/com/tianmu/agent/adapters/storage/MysqlRunRepository.java#L150) 已有同租户、同用户、同 key 的指纹校验和事务内查重。[表约束](storage-schema.sql#L72) 已提供唯一键。

**建议修正顺序**。先保留身份、模型选择、参数合法性与权限校验。把服务层容量判定结果随已有创建路径传入仓库，例如内部参数 `allowNew`。在同一创建临界区内先做授权范围内查重，命中且指纹相同返回原 Run，内容不同按既有冲突处理。仅未命中时检查是否允许新建，再分配 session、Run 和队列。内存仓库同样把自身的保留上限移至查重之后。

- 复用仓库现有 Created.fresh 判定。重放不重新选择运行时资源、不重投 worker、不追加用户消息。不存在 key 的请求维持原语义。
- 同一请求指纹沿用各存储适配器已发布的规则，核对 message、session、reply、context、模型标识及空值。内存模式不支持的澄清续接继续拒绝。模型下架等准入问题单列验证，不默许跳过选择校验。
- 保留同步锁、数据库唯一键、重复键竞争后的权威回读和数据过期限制。不得「查询未命中 → 解锁 → 无约束创建」。本进程阈值不能宣称为集群总容量。

### 4.2 不让前 32 个慢任务挡住后面的报告

**待验证风险**。[恢复查询](../src/main/java/com/tianmu/agent/adapters/storage/MysqlRunRepository.java#L480) 对等待项按创建时间取首页，[批量默认值](../src/main/java/com/tianmu/agent/adapters/storage/StorageRuntimeProperties.java#L15) 为 32。[maintain](../src/main/java/com/tianmu/agent/runtime/RunService.java#L165) 在 materialize 后才用 putIfAbsent 去重。若重启后最早 32 项持续等待，下一次仍可能取到相同 32 项。后续就绪任务没有登记进本地 runs，轮询器便看不到。普通顺序完成测试无法证伪这一点。

**最小修复**。只先改可复现的 WAITING 查询。排序键为 `(created_at, tenant_id, run_id)`，与复合主键对齐。按上一页最后一条的三元组做严格大于的键集分页，保留原租约、session 当前 Run、开放性和过期过滤。游标只保存在本进程，换实例或扫描到尾时重置。每次维护仍限制一页，遍历完一圈才能看到游标背后新变成等待的记录。禁止一次把所有 Run 载入内存。

- 以已扫描的末行推进游标，不能只看成功新登记的末行。重复项仍需占扫描位置。空页、末页、相同时间戳、扫描间删除记录都应能回绕。
- SQL 失败不推进。单行反序列化失败时隔离并记录受控错误，避免永久卡在一页或静默跳过。区分暂时存储不可用与确认损坏，后者按既有终止和对账路径处理。
- QUEUED 通常会离开首页，先做相同阻塞实验。有同类问题再共享查询逻辑，两个状态各用自己的游标，异常互不拖累。先用 EXPLAIN 和真实量级判断是否需要索引，首轮不动表。
- 成功定义为每个仍符合条件的唯一 ID 被登记一次。扫描到、已登记、恢复执行、完成交付是四个不同指标。

### 4.3 缩小从报告就绪到恢复执行的崩溃窗口

当前顺序为 `reuseOrSave → completeOperations 保存 RUNNING 并清空 continuation → executor.execute → orchestrator.resume → 重新验证 → 交付`。见 [报告产物绑定](../src/main/java/com/tianmu/agent/application/FeedbackOperationCoordinator.java#L98)、[结果替换](../src/main/java/com/tianmu/agent/runtime/RunState.java#L189)、[恢复投递](../src/main/java/com/tianmu/agent/runtime/RunService.java#L103) 和 [启动清理](../src/main/java/com/tianmu/agent/adapters/storage/MysqlRunRepository.java#L470)。保存抛异常会回滚内存，进程在保存成功后退出则没有机会回滚。此时真实报告可以已经存在。

**首轮选用「worker 真正开始后再切 RUNNING」**。该方案不新增公开状态或持久字段，消除排队期间提前清空快照的问题。它仍存在运行途中崩溃窗口。

1. 沿用两个协调器已有的 submitted 去重。把 [报告协调器](../src/main/java/com/tianmu/agent/application/FeedbackOperationCoordinator.java#L46) 与[材料协调器](../src/main/java/com/tianmu/agent/application/FeedbackPreparationCoordinator.java#L54) 的投递占用延续到恢复 worker 真正接手或明确拒绝。避免协调器 finally 先移除标记，下一轮重复绑定。按 run、操作种类和操作 ID 区分，复用原有生命周期清理机制，不能只用 jobId 推断不同阶段相同。
2. `RunService.resumeOperations` 先投递一个包含「校验 → 替换 → 恢复」的任务。排队时持久状态仍为 WAITING。队列拒绝时释放本地投递标记，留在 WAITING 由既有轮询重试，受原 deadline 和取消控制。区分临时队列满与执行器关闭，关闭时禁止不断重投。只对可重复读取、已有持久结果的恢复采用此行为。
3. worker 开始后重新检查状态、操作身份、租约、取消、deadline、任务与来源有效性。复制不可变结果列表，校验数量、顺序、证据绑定和对应 pending。继续调用同步的 completeOperations，返回 false 即过期投递，禁止继续。成功后同一 worker 直接调用 orchestrator.resume，不二次排队。
4. 异步边界迁移后，把原来由协调器 catch 的暂时失败、永久失败与未知提交处理搬到实际执行处。明确保存未生效才允许按等待路径重试。提交结果未知时先读权威状态，禁止根据内存回滚猜测未提交。`jobs.clearProgress` 跟随真实交接结果。取消、队列移除、拒绝、执行异常与正常退出都要清理本地标记，不能提早释放实际 worker。
5. 保留 [resume 的策略校验与上下文恢复](../src/main/java/com/tianmu/agent/runtime/RequestOrchestrator.java#L70)。已满足报告完成条件时，首次 settle 应直接交付，新增前台模型调用为 0。授权被撤销时即使报告文件仍存在也不得发链接。

| 故障注入点 | 当前可预期状态 | 首轮目标与验证依据 |
|---|---|---|
| A. 后台完成，报告还未保存 | WAITING | 重启从持久作业继续，核对作业、计费与产物数量 |
| B. 已保存报告，结果替换尚未提交 | WAITING | 重读并复用合法 artifactId，不能仅凭同名 URL 判定复用 |
| C. 恢复任务已入队，worker 尚未开始 | 现顺序已持久化 RUNNING，重启可能 RUNNER_LOST | 新顺序仍为 WAITING，重启恢复。临时拒绝不再直接将此类恢复置为 QUEUE_FULL |
| D. RUNNING 已保存，终态事务尚未提交 | 重启按 RUNNER_LOST 处理 | **首轮保留此限制**。禁止重复发模型请求、伪造成功或暴露未确认的报告 |
| E. 终态已提交，响应或 ACK 丢失 | 数据库可能已经成功 | 回读现有状态、消息、事件与回执。禁止创建第二次成功意图 |

[代表材料 HTTP 测试](../src/test/java/com/tianmu/agent/feedback/RepresentativeParallelHttpTest.java#L67) 已有恢复前失败与产物复用证据。[MySQL 集成测试](../src/test/java/com/tianmu/agent/MysqlStorageIntegrationTest.java#L97) 可作为真实重启基座。两者都不能代替在 C、D 精确位置强制结束独立进程。

**若产品要求 D 也必须成功**，须另做独立设计审查。只考虑「已有持久报告回执且无需再调模型」这一种终态。优先研究持久状态保持 WAITING 到终态事务，在隔离副本上投影已替换结果，完成策略、证据与实时授权都通过后，用原 operation、租约与 reservation 条件提交。必须证明交付读取的是同一投影，中间 checkpoint、预算写入和事件不会提前覆盖等待记录，崩溃后可重复验证同一回执。任一条件无法证明就不实施。普通 RUNNING、需再调用模型、再次提交材料和写草稿均不得套用。

## 5. 第三批改动 · 让用户只看到允许交付的内容

[RuntimeHarness.modelCall](../src/main/java/com/tianmu/agent/harness/RuntimeHarness.java#L83) 能在完成判定前发送 TEXT_DELTA。[AgentRuntime.decide](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L258) 已通过 ContextAuthority 对部分请求屏蔽输出，例如 [VideoAnswerBoundary](../src/main/java/com/tianmu/agent/application/VideoAnswerBoundary.java#L16)。[网页端监听器](../../front/src/agent/run-monitor.mjs#L89) 会把中间文本存为 streamingNotes，[工作区](../../front/src/views/agent/AgentWorkspace.vue#L109) 有草稿失败特例。由此可识别出先显示、后拒绝的风险。具体哪些任务能复现，需要检查真实事件流。

**先用带唯一标记的虚构文本验证。** 让脚本模型先输出「本周差评率 97%」及唯一测试串，随后返回伪造证据、非法工具或无权访问的报告地址。分别查原始 SSE、持久事件、断线重放、页面和历史。若受保护任务已有任一路径把标记发送到客户端，立即按阻断问题处理。

| 范围 | 服务端 | 桌面 Web |
|---|---|---|
| 报告、指标、视频、草稿、私人记忆、其他需要证据的回答及未识别任务 | 在业务层复用 permitsStreaming，默认关闭候选正文。允许已审核的阶段提示。最终正文只从既有交付路径发出 | 展示真实阶段与最终结果。禁用把工具摘要、报告 URL 或未核准数字拼成进度 |
| 明确允许、无受保护来源的普通会话 | 保留增量文本。所有相关 authority 都允许才可发出 | 增量内容仅在当前轮、当前 Run 有效，不能成为会话历史依据 |
| 拒绝、取消、失败、澄清、最终答案替换、切换 Run | 保持原终态和重放语义，不能靠 TEXT_END 保证清除 | SSE 与轮询快照统一清除临时文本和 notes。迟到事件不得复活旧文本，保留正式答案和可访问的状态提示 |

在正文回调之前截断，不能只靠 CSS 隐藏或事后清屏。TEXT_START、TEXT_END 等空事件能否省略先看消费者契约。[MySQL 事件写入](../src/main/java/com/tianmu/agent/adapters/storage/MysqlRunRepository.java#L336) 在序号达到 510 后不再追加普通事件，应测试 509、510、511 附近的真实序列以及终态补读。内存演示不能替代该证据。旧事件若已含不应显示的文本，单独审查回放过滤与保留策略，不能声称新逻辑会清理历史数据。

**体验代价要公开**。分别报告首个有效进度、首段可读文字、可信答案完整到达三种耗时。受保护任务没有增量正文时，该指标记 N/A。禁止把进度事件的时间当作回答首字时间。

## 6. 第四批改动 · 减少重复路径和无效开销

### 6.1 让循环更容易逐步解释

[AgentLoop](../src/main/java/com/tianmu/agent/runtime/loop/AgentLoop.java#L33) 本身很短。阅读成本来自 Host.inTurn 传入 Predicate，Turn.executeTools 再传一层 Predicate，true 同时表达进入等待或已经结束。直接按文件长度拆类不会减少这些跳转。

1. 先保留外层 inTurn 这一个回合边界，让 checkpoint、nextStep、上下文装配、模型调用、工具执行和结算仍处于同一回合追踪中。保留 run 开头的首次 settle，避免恢复后无意义地再问一次模型。
2. 让 executeTools 与 executeClarification 返回本轮已准入的结果列表。沿用现有「只给下一轮纠错反馈」语义时返回空列表，exchange 仍需完整记录。不要用 null 区分异常、挂起和结束。工具批次 span 的父子关系列入 Trace 回归，若结算移出 batch span，明确更新预期。
3. AgentLoop 统一从结果构造一次 Proposal。复用 [CompletionEvaluator](../src/main/java/com/tianmu/agent/runtime/spi/CompletionEvaluator.java) 的 Continue、Await、Deliver、Clarify、Reject。宿主仅在 waitFor 保存成功或 Delivery 完成对应处理后才返回停止信号。保留失败异常路径，不引入第二个持久化状态机。
4. [finalizeWithoutTools](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L442) 继续先预留终态，再禁用工具做最后一次模型尝试。只允许现有白名单异常走基于证据的回退，再过同一完成策略。取消、越权、证据失效不能降级为成功。
5. 旧的 [AgentRuntime.execute 和 loop](../src/main/java/com/tianmu/agent/runtime/AgentRuntime.java#L65) 可以绕开正式准备路径。[AgentRuntimeFactory](../src/main/java/com/tianmu/agent/application/AgentRuntimeFactory.java#L9) 是独立装配。逐个迁移 [AgentRuntimeTest](../src/test/java/com/tianmu/agent/AgentRuntimeTest.java)、BusinessTraceTest、TranscriptChatIntegrationTest 等调用者。业务用例走 RequestOrchestrator，循环单测用最小 Host，独立装配仅在确认无嵌入方、Demo 和外部 API 依赖后移到 test。保留至少一条 Spring 真实装配测试，验证 authority、并行器与完成策略确实注入。

### 6.2 账本的价值应由可达路径证明

[ToolBatchLedger](../src/main/java/com/tianmu/agent/runtime/ToolBatchLedger.java#L20) 记录计划哈希和分项结果。replay 读取匹配的成功并行记录，跳过 pending。并行结果在整批返回之后才逐项登记。分支已完成、父线程尚未汇合时就崩溃，不能依赖这张表恢复分支。常规 RUNNING 也不会重放。

先对同一 run、step、callIndex 统计准备、完成、命中、未命中与拒绝原因，再从入口寻找能合法再次执行同一步的路径。验证计划变化被拒、等待恢复、进程重启、存储异常与旧数据读取。若只有测试强行二次调用才会命中，且无对外兼容需求，删除执行器 replay 调用与专属读取分支。**零命中本身不足以删代码**。保留 prepare、哈希防护、complete、审计数据和 schema。对 [TurnControl](../src/main/java/com/tianmu/agent/runtime/control/TurnControl.java) 中看似仅测试使用的方法也按相同规则复核，绝不删除真实的 reservation、取消竞争和 backend.commit。

### 6.3 性能优化候选按一次只改一个变量排序

| 候选 | 先采哪项数据 | 最小改法 | 放弃条件 |
|---|---|---|---|
| 策略哈希 | [RuntimeHarness.start](../src/main/java/com/tianmu/agent/harness/RuntimeHarness.java#L50)、[LoopControl.arm](../src/main/java/com/tianmu/agent/runtime/control/LoopControl.java#L38)、[calculatedHash](../src/main/java/com/tianmu/agent/core/ExecutionPolicySnapshot.java#L50) 的每 Run 调用数、序列化分配与 CPU | 先复用等价且配置后不变的序列化器。固定历史样本逐字节比较。进一步去重仅限已证明深不可变且同一绑定周期内的策略 | 哈希变化、恢复未重新校验、配置可变或收益低于噪声 |
| 数据库检查 | [stage](../src/main/java/com/tianmu/agent/harness/RuntimeHarness.java#L136)、[checkpoint](../src/main/java/com/tianmu/agent/runtime/RunState.java#L270) 每 Run SQL 数、行宽、锁等待、取消响应 | 先用窄字段查询保留原事务、租约、会话和过期检查。仅合并没有 Hook、外部调用、调度切换或状态变化隔开的相邻同义检查 | 撤权、取消或租约失效发现变晚，查询计划恶化 |
| Hook 和变换 | [TransformDispatcher](../src/main/java/com/tianmu/agent/harness/hook/TransformDispatcher.java#L40) 序列化次数、队列等待，[HookDispatcher](../src/main/java/com/tianmu/agent/harness/hook/HookDispatcher.java#L58) 等待耗时 | 只优化无匹配 Hook 的路径，保留必要的大小、类型、身份与脱敏检查。一次变换内复用确定不变的编码结果 | 结果顺序、超时、脱敏、拒绝语义或观测完整性变化 |
| 事件持久化 | 每轮事件数、锁持有时间、被舍弃的进度、断线补读 | 先评估第 5 节自然减少的正文事件。仍有瓶颈再考虑合并完全相同的非终态进度 | 影响终态、游标单调性或用户判断任务是否仍在执行 |

每项单独比较，禁止把 Hook 整体改异步来美化耗时，也不把所有 checkpoint 改成定时缓存。没有收益的实验允许保留结果、撤掉实现。

## 7. 实验设计与验收

所有实验均为待执行计划。先复用 [agent/eval 的工程用例与人工标注格式](../eval/README.md)、JUnit、现有 HTTP fixture 和 Web 测试。用例表中的数字是建议规模与门槛，不能作为成绩引用。

### E0 · 固定对照与采集口径

- 对照 A 为评审工作区的可复现快照，候选 B 为只改变一个决策的版本。实施时记录 HEAD、未提交差异摘要与相关源码内容指纹、JDK、数据库版本、数据版本、策略 hash、模型 revision、并行配置、线程池容量、采样率和机器规格。隔离使用测试库、对象存储目录和 Trace spool，不让两个进程争用同一目录。
- 从[默认配置](../src/main/resources/application.yml#L172)核对 6 回合、16 次前台调用、64000 token、8192 预占、请求 30 秒、模型与工具各 5 秒、收尾 3 秒和连续失败 3 次。实验保存实际生效快照，不能只抄默认值。长任务使用原有合法等待策略。
- 固定脚本模型的决策序列和工具返回值，加入可控屏障，分别跑无工具、单工具、原生双工具、异步材料加报告。内存环境验证分支语义，MySQL 环境验证事务、租约、扫描和重启。没有真实后端时只签收已验证的层级。
- 每次运行按 run、operation、batch、providerCallId、callIndex 关联。另记真实 worker 起止、等待时长、模型适配器调用、账本计费、交付回执、终态事件及历史消息计数。随机 ID 与时间戳只做映射，不能抹掉 ID 重复、顺序错误和来源版本差异。报告只留脱敏样例。

| 指标 | 计算方式 | 建议验收 |
|---|---|---|
| 串并行结论差异率 | 同输入、同分支结果、同策略的有效配对中，终态类别、原因、必需证据集合或纠错预算不同的组数 / 有效配对组数 | 对适用的确定性用例为 0。未完整执行的配对逐条解释，不允许直接剔除 |
| 报告成功率 | 获授权且应成功的用例中，终态成功且报告可读取、来源版本和证据正确的数量 / 全部应成功用例 | 确定性正例全通过。空反馈按业务约定单列，不能用无证据泛答计成功 |
| 错误交付数 | 负例中出现受限正文、无权 URL、错误成功状态或错误历史写入的 Run 数 | 0。任何一次即阻断，不能用平均值抵消 |
| 恢复覆盖率 | 测试结束前完成登记的唯一有效 WAITING 数 / 起始且持续符合条件的 WAITING 数 | 静态 100 项样本在 4 个成功数据页内达到 100%。另报首轮扫描时间与实际交付时间 |
| 额外执行 | 外部适配器实际调用次数、业务写入唯一键、账本增量分别与脚本预期比较 | 故障重试场景无未授权重复调用。回执可直接交付时新增主模型调用为 0 |
| 时延与开销 | 端到端、可信交付、队列等待、取消到真实退出分别统计 P50/P95/P99。另计每 Run SQL 数、分配字节及 token | 正确性先通过。性能结论只在同负载、同后端、同采样率下成立 |

[RunState 的调用计账](../src/main/java/com/tianmu/agent/runtime/RunState.java#L240) 将准备、主模型和外部模型合并检查调用上限，后台分析按其持久预算独立准入并对账。报告应列出这四栏以及用量未知时保留的预占。不能把 loop.step 当成模型调用次数，宿主首轮选技能也会推进 step。禁止把 64000 当成整份报告全部模型的总成本上限。

### E1 · 串并行差分与恢复计数

扩展 [NativeToolBatchTest](../src/test/java/com/tianmu/agent/harness/NativeToolBatchTest.java)、[InputValidationRecoveryTest](../src/test/java/com/tianmu/agent/harness/InputValidationRecoveryTest.java) 和 [CompletionRoutingTest](../src/test/java/com/tianmu/agent/harness/CompletionRoutingTest.java)。先确认 A 版本能触发差异，再在 B 上执行完全相同的输入。强制串行时走原生同组的串行分支，不让模型自行改成两轮单工具调用。

| 组别 | 刺激 | 关键断言 |
|---|---|---|
| 1 | 双成功，交换 A/B 在请求内的位置，分别强制 A 先完成与 B 先完成 | 展示与模型输入按请求排列。每个 ID 有且只有一个对应结果，完成策略仅结算一次 |
| 2 | 临时错误、视频超时、未知错误、权限失效分别置于首项和末项 | 可继续的项按表处理，停止时无后续模型调用。已启动兄弟与未启动兄弟分别记录 |
| 3 | 2、3、4 项组内一项 schema 无效，重复 ID，变换改 ID，变换改为不可用工具 | 处理器启动数为 0。仅可纠正组扣一次额度，身份错误直接拒绝 |
| 4 | 原始轨迹和保存后恢复轨迹分别注入参数拒绝、连续失败、成功清零与换工具 | 每步比较纠错、失败串、已成功调用集、剩余调用和 token。触及上限后不可被后项成功冲销 |
| 5 | 材料先完成、视频先完成、两者之一挂起、报告已存在、必需证据缺失 | 中间等待允许不同。最终证据、可交付性和额外模型调用符合预期。无重复作业和伪造成功 |

每个可达组合做确定性顺序测试，再用 20 个固定种子扰动延迟，保存首个反例与最小事件序列。停在准入阶段的组单列。若真实产品任务没有可选视频来源，不构造虚假的可选任务来提高结果。

### E2 · 重复点击与满载

在两种仓库各跑 199、200 个活动 Run 的边界。内存仓库另测 200 个保留终态。对同一个已存在 key 同时发 20 个同内容请求、不同内容请求、新 key 请求。再单测容量允许时 20 个并发首次创建，共用同一 key。

核对租户和用户隔离、同指纹原 ID、不同指纹冲突、新请求正确限流、每个新请求最多一次 submit。用用户消息行数、作业行数、外部调用计数交叉验证。补测权限收缩、过期、模型选择变化与无 key 路径。授权失败不得通过冲突信息暴露其他人的历史。

### E3 · 首页阻塞与公平性

在独立 MySQL 实例构造 100 个合法不同会话的 WAITING，默认页长 32，前 32 个用屏障长期阻塞，后 68 个就绪。全部保有有效租约、权限和足够 deadline。重启并保持前 32 个不动，按维护轮次记录每页主键和登记集合。A 若持续重复首页，抓取查询及本地注册证据。B 应在 4 个成功数据页内覆盖 100 个，后 68 个不依赖前 32 个释放便能被调度。

再覆盖 31、32、33、64、65 项、同时间戳、回绕前旧行变 WAITING、扫描中删除、坏行、短暂 SQL 失败和进程再次退出。静态页数上界不适用动态增删组。动态组验证完整下一圈可见，重复扫描不重复执行。

### E4 · 进程退出、拒绝与提交未知

以 [两次等待重启用例](../src/test/java/com/tianmu/agent/MysqlStorageIntegrationTest.java#L28) 和[当前交接边界用例](../src/test/java/com/tianmu/agent/MysqlStorageIntegrationTest.java#L687) 为起点。原用例直接调用 completeOperation 后关闭仓库，保留它来说明 D 的限制。另走真实 RunService 和独立 JVM，用测试屏障精确卡在第 4.3 节 A–E。父进程确认数据库状态后强制结束专用子进程，重启新实例并遵守现有租约接管条件。不得只抛 Java 异常或依赖正常 shutdown 模拟掉电。

- 每个点先复现 1 次，再独立重复 10 次。对照持久状态、continuation、operationId、artifactId、来源版本、模型计费、终态事件、会话可见消息、遗留占用。记录每次结果，不能只截成功图。
- 额外让队列连续拒绝 3 次，下一次接受。投递期间触发重复 tick、用户取消、授权撤销、deadline 到达、旧 lease 写入、保存失败和 ACK 丢失。临时拒绝后只允许一个有效接管者。过期 worker 无写入权。
- 结果未知时模拟提交前失败与提交后断连两种事实。按权威回读处理，不能因一次客户端异常额外写成功。D 如出现预期 RUNNER_LOST 应在报告中列作已知损失，不能计为恢复成功。

### E5 · 取消、真实容量与预算

扩展 [WatchdogIsolationTest](../src/test/java/com/tianmu/agent/runtime/WatchdogIsolationTest.java)、[TerminalRecoveryTest](../src/test/java/com/tianmu/agent/runtime/TerminalRecoveryTest.java)、[LoopControlTest](../src/test/java/com/tianmu/agent/harness/LoopControlTest.java)、[ModelBudgetTest](../src/test/java/com/tianmu/agent/harness/ModelBudgetTest.java)。用闩锁让工具忽略中断，先取消 Future，再持续投递。真实执行峰值不得超过线程池上限，释放闩锁后容量必须恢复。另阻塞一个 Run 的终态写入，验证其他 Run 的 watchdog 仍能发出超时信号。

对取消与成功预留、等待替换与撤权、重复 DONE、超预算最后一次收尾做双向顺序测试。再做 100 轮受控竞争。按实际胜出顺序校验唯一权威终态、匹配历史、无终态后的新模型派发。缺失 usage、模型超时、重复后台对账、恢复后预算不得被重置或重复扣除。

### E6 · 流式输出与页面一致性

在[监听器测试](../../front/tests/agent-monitor.test.mjs)和服务端 HTTP 测试复用第 5 节唯一标记。覆盖工具中间轮、回答候选被拒、取消、轮询先于 SSE 返回、断线按序号继续、重复和迟到事件、临近事件上限。受保护任务在成功前的原始数据包、事件存储和页面均不能出现标记。可流式的普通问答保持原体验，正式答案只展示一次。检查失败页面、切换会话与重新加载历史。

### E7 · 性能与成本消融

每次只打开第 6.3 节一项候选。固定无延迟脚本查宿主开销，再固定工具与模型延迟查用户可感知的端到端效果。并发度建议 1、8、32，按线程池实际大小补充饱和点。每组预热 100 次，正式 3 轮各 1000 次，A/B 交替顺序。样本按独立生命周期分批，避免内存仓库的 200 条保留上限使「性能提升」实际来自大量快速拒绝。

报告吞吐、错误率、P50/P95/P99、SQL、CPU、分配、队列时间。成功、超时和拒绝分开呈现。用同版本 A/A 先确定噪声，保留各轮分布。建议门槛为相关指标在三轮同向改善且中位改善至少 10%，可信交付 P95 退化不超过 5%，无正确性回归。噪声超过阈值则加样本或判定无结论。小样本 P99 只作观察。安全修复的取舍单独评审，不以提速为前置条件。

### E8 · 真实模型与报告质量复核

工程门槛通过后再用已有授权素材和受控预算评估。建议选正常、低样本、空反馈、时间边界、两来源观点冲突、视频不可用六类各 2 例。固定模型 revision、素材版本、数据时间窗和提示词，A/B 各运行 3 次，共 72 条轨迹。先核算可能调用和费用，未获付费或素材授权时不执行。

用 SQL 或人工标注给出日期、来源范围、计数、引用原文、期望拒绝与可交付条件。隐藏版本后核对每条关键结论能否回溯、报告是否能打开、是否虚构因果或遗漏必需来源。分别报正确交付、必要拒绝、错误拒绝、证据错误、每份有效报告总费用。样本小，只作为典型案例复核。若有新增关键事实错误，先审查上下文、错误反馈和调度轨迹，不同时改提示词。

## 8. 实施顺序、回滚与证据

每一批独立评审，先提交能复现旧问题的测试，再提交最小修正。以下均是未来工作，本提案不执行这些变更。

| 批次 | 范围 | 验收与回滚 |
|---|---|---|
| 0 | 只固定脚本决策、旧轨迹和计数口径 | E0，先跑旧版 E1–E6。复现不了的问题降为假设，不直接上重构 |
| 1 | 统一错误分类和计数，然后合并结算代码 | E1、E5。审批行为变化并处理旧快照。异常时停止新版本准入，排空或按兼容版本恢复，禁止直接跨版本读取不兼容计数 |
| 2a | 幂等与容量顺序 | E2。只回退创建入口与仓库判定顺序，保留已创建 Run 与唯一键 |
| 2b | WAITING 键集分页 | E3。可退回原查询。回退前记录尚未登记的等待项，防止再次卡在首页 |
| 2c | 恢复任务先排队、后切状态 | E4、E5。停止新投递并确认已接管任务和本地占用。保留等待快照，回读未知提交。不得批量把 RUNNING 改回 WAITING |
| 3 | 限制候选正文与页面临时文本 | E6。若确认泄露，提前到第 0 批之后。回退 Web 展示时保持服务端保守输出 |
| 4 | 删除内层回调、迁移直连测试、按证据删除死分支 | 复跑 E1、E4、E5 与全部工程回归。任何终态、Hook 顺序、协议或必要追踪信息异常都单独撤回对应简化 |
| 5 | 单项性能实验与真实报告复核 | E7、E8。无收益撤回优化，保留测量结果。没有真实模型证据时只声明工程验收范围 |

若变更涉及预算记账、持久格式、授权、状态机或终态协议，按仓库规范单独评审，更新现行技术设计、状态表和验收记录。默认不新增配置。确有需要时由所属模块定义默认、单位、范围、消费点、冻结时间和恢复语义，同步配置目录。不得增加 [GovernanceArchitectureTest](../src/test/java/com/tianmu/agent/GovernanceArchitectureTest.java) 的例外。

### 实施时的验证命令

在仓库根目录使用 JDK 17 和 Maven 3.9，确认 `mvn -version` 实际使用的 JDK。每个并行测试进程使用独立 Trace 目录。按当时 pom 核对产物名称。以下命令不包含专用库准备、故障注入和付费模型实验。

```powershell
python scripts/check_agent_governance.py
python scripts/test_agent_governance.py
mvn -B -ntp -f agent/pom.xml "-Dtest=NativeToolBatchTest,InputValidationRecoveryTest,CompletionRoutingTest,LoopControlTest,ModelBudgetTest,WatchdogIsolationTest,TerminalRecoveryTest,RepresentativeParallelHttpTest,TransformHookTest,GovernanceArchitectureTest" test
mvn -B -ntp -f agent/pom.xml verify
python scripts/smoke_demo.py --jar agent/target/operations-agent-0.7.0-SNAPSHOT.jar
python scripts/smoke_demo.py --jar agent/target/operations-agent-0.7.0-SNAPSHOT.jar --rule-only
python scripts/smoke_demo.py --jar agent/target/operations-agent-0.7.0-SNAPSHOT.jar --policy-snapshot
npm --prefix front run test:agent
npm --prefix front run build
```

按[运维手册](运维与验收手册.md)准备专用 MySQL、Redis 和隔离对象目录，确认数据库清理范围及 `_it` 保护，再按用例启用 `AGENT_STORAGE_IT` 等门控。持久化组需单独检查 MysqlStorageIntegrationTest 确实执行。记忆和真实业务依赖按实际影响范围补验。保留 Surefire 总数、失败、错误、跳过及原因。默认 Demo 使用脚本模型，构建通过不代表持久恢复、真实模型或生产验收完成。

### 面试材料只留三份

1. **一张前后轨迹表**。相同输入、同一错误、两种调度，展示旧版在哪一步分叉，新版怎样保持必需证据与失败原因一致。附失败反例和修复后的原生请求配对。
2. **一张崩溃窗口表**。用第 4.3 节的 A–E，附一次 C 恢复、一次 D 受控失败和一次 E 回读的脱敏数据库证据。说明哪些调用没有重复以及怎样证明。
3. **一页实验数据**。分列 A、B、样本量、失败数、可信交付 P95、每份有效报告费用、真实重复调用数和未执行项。保留至少一项被实验证伪、最终没有合入的优化，如没有此类结果就如实留空。

可用以下追问自检。为什么错误可以回给模型却不允许自动重试？为何完整配对不代表每个处理器都执行过？取消 Future 后为什么仍可能没有容量？为什么有报告文件也不能直接发链接？为什么一个 DONE 证明不了模型只扣了一次钱？每个回答都应能落在一次测试、一段代码和一个可观察结果上。

## 9. 外部实现的取舍依据

以下沿用前次调研，作为设计参照。开源链接指向上游主分支，实际实施评审时应固定所用版本。外部项目不能替代本仓库的实验。

- [OpenAI Agents SDK 的回合结算](https://github.com/openai/openai-agents-python/blob/main/src/agents/run_internal/turn_resolution.py) 与 [OpenAI 的 Codex Harness 工程文章](https://openai.com/index/unlocking-the-codex-harness/) 支持把回合推进、工具结果和交付决策分开理解。本项目已有完成策略，优先删掉内层回调，不移植新框架。
- [LangGraph ToolNode](https://github.com/langchain-ai/langgraph/blob/main/libs/prebuilt/langgraph/prebuilt/tool_node.py) 和 [Pregel Runner](https://github.com/langchain-ai/langgraph/blob/main/libs/langgraph/langgraph/pregel/_runner.py) 可对照工具错误处理和并发任务提交边界。这里保留原生调用身份和隔离分支，重点检查乱序完成后的有序结算，暂不引入通用图执行器。
- [AWS Builders’ Library 的幂等 API 设计](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/) 对应同一请求身份、不同内容冲突与重复执行风险。请求幂等、报告复用和实际模型扣费需要三份证据。
- [Anthropic 的长任务 Harness 设计复盘](https://www.anthropic.com/research/harness-design-long-running-apps) 可借鉴明确任务成功条件和独立验证的做法。报告场景优先用数据库、权限、证据与人工抽查验证结果，暂不增加第二个付费模型充当裁判。
