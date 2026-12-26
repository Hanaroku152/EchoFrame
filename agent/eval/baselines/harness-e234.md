# Harness E2、E3、E4 重构与前后实验

> 本页记录原工作区冻结样本，数字不能直接归到移植后的主干。

2026-12-26 · 本地验证，未发布 · 关联[重构方案](../../docs/Harness优化与重构方案.md)第 4 节、[E0/E1 基线](harness-e01.md)。

[汇总数据](harness-e234.json)来自两版测试进程的结构化日志。[崩溃逐轮对照](harness-e4.csv)按轮次和故障点配对，50 行分别保留旧版和新版被杀前的状态、快照存在标记、恢复结局、错误码、DONE、助手消息和主模型调用数。

## 面试时可以用第 0 轮的 C、D 两行解释设计取舍

C 和 D 在旧版都留下 RUNNING，重启时数据库无法区分「还在排队」和「已经执行」。即使报告文件存在，也不足以推断后面的操作有没有执行过。新版将状态切换推迟到 worker 接手，排队时仍能依靠原操作和快照恢复。到 D 点，系统再次失去这种区分能力，因此保留失败。这个实验能证明的是排队期间不再丢失恢复依据。它没有证明任意外部操作都能恰好执行一次。

生产改动共 5 个文件，新增 140 行，删除 24 行。没有增加状态、表、调度器或配置。三处改动分别回答了「这次请求是否需要新容量」「等待任务何时能被看到」「从哪一步起无法安全重试」。

## E2 · 重复请求与容量

[RunAdmissionTest](../../src/test/java/com/tianmu/agent/harness/RunAdmissionTest.java) 用 20 个调用线程同时发起同键首次创建，确认只得到一个 ID、一次投递，再补齐到 199 和 200 个活动 Run。执行器只记投递，不消费任务，使容量可控。200 时交错提交 20 个相同请求、20 个同键不同内容请求和 20 个新键请求。两种仓库分别测一遍。MySQL 另核对 USER 消息行数。

| 仓库及观察 | 旧版 | 新版 |
|---|---|---|
| 两种仓库的 20 个并发首次请求 | 均只创建 1 个 | 均只创建 1 个 |
| 两种仓库在 199 个活动 Run 时 | 重放和冲突均正确 | 均正确 |
| 内存满载，取回原 ID / 正确识别冲突 / 拒绝新建 | 0 / 0 / 20 | 20 / 20 / 20 |
| MySQL 满载，取回原 ID / 正确识别冲突 / 拒绝新建 | 0 / 0 / 20 | 20 / 20 / 20 |
| 满载后权限收缩 | 两种均报容量不足 | 两种均为 FORBIDDEN |
| 无 key 的新请求 | 两种均拒绝 | 两种均拒绝 |
| 200 个 Run 均已终止，仍在保留期 | 内存拒绝，MySQL 可重放 | 两种都可重放 |
| 每种仓库累计投递 / MySQL 用户消息 | 200 / 200 | 200 / 200 |

改动落在 [RunService](../../src/main/java/com/tianmu/agent/runtime/RunService.java)、[RunRepository](../../src/main/java/com/tianmu/agent/runtime/store/RunRepository.java)、[MemoryRunRepository](../../src/main/java/com/tianmu/agent/adapters/storage/MemoryRunRepository.java) 和 [MysqlRunRepository](../../src/main/java/com/tianmu/agent/adapters/storage/MysqlRunRepository.java)。满载且有 key 时将新建许可设为 false。仓库在同一锁或事务内先核对归属、有效性与请求指纹，仅对未命中请求执行新建容量检查。MySQL 还会在披露冲突前检查旧会话和权限。保留模型选择、同步创建入口、数据库唯一键及内存留存上限。此处 200 是进程准入限制，测试没有测分布式限流或并发吞吐。

## E3 · 等待任务扫描

[RunRecoveryIntegrationTest.blockedFirstPage](../../src/test/java/com/tianmu/agent/harness/RunRecoveryIntegrationTest.java) 使用 100 个不同会话的真实 WAITING 记录。重开 MySQL writer，调用四次 RunService.maintain，每页 32。前 32 项人为保持阻塞。其余 68 项由测试提供就绪结果，使用真实恢复投递，计数回调代替下一阶段业务。四页扫完再统一发放结果，确保扫描期间集合不变。

| 观察 | 旧版 | 新版 |
|---|---:|---:|
| 四次维护后累计登记数量 | 32、32、32、32 | 32、64、96、100 |
| 后 68 个就绪任务进入恢复回调 | 0 | 68 |
| 四页覆盖率 | 32% | 100% |

旧版取最早一页后才在内存去重。最早任务一直留在 WAITING 时，结果集不会向后移动。新查询按 `(created_at, tenant_id, run_id)` 严格递增，使用扫描末行推进，保留 writer、session、当前 Run、有效期过滤。短页或空页回到起点，新 writer 从头扫描。SQL 读取失败不推进。单条恢复异常只记录 ID 和受控分类，保留原记录等待修复并在后续轮次重查。QUEUED 保留原查询，与 WAITING 分开捕获异常。

页数结论仅适用于此静态集合。整页恰好读完时，下一次可能出现用于回绕的空页。游标前新增的等待项要等下一轮。损坏记录仍需处理，不会因扫描越过就自动修复。此次没有引入索引或改表。


## E4 · 报告交接与进程崩溃

每版重复 10 轮，每轮启动一个独立 Java 子进程，持有 MySQL 单写锁，处理五个独立报告 Run。父进程用另一条数据库连接读取五个持久状态，确认测试子进程已停在屏障，再对这个子进程执行 `destroyForcibly`，等待退出与 MySQL 释放锁。新 writer 走原有启动恢复逻辑。每个故障点每版有 10 份观测，同轮共享一个进程故障。正式对照两版合计 20 次强制退出、100 个报告 Run。

| 注入点 | 旧版重启后 | 新版重启后 |
|---|---|---|
| A · 反馈证据已持久化，报告文件未写 | 10/10 成功 | 10/10 成功 |
| B · 报告已保存，尚未申请恢复 | 10/10 成功 | 10/10 成功 |
| C · 恢复已入队，worker 尚未执行 | 0/10 成功，全部 RUNNER_LOST | 10/10 成功，沿用原 artifactId |
| D · 结果绑定已保存为 RUNNING，尚未交付 | 0/10 成功，全部 RUNNER_LOST | 0/10 成功，全部 RUNNER_LOST |
| E · 终态事务已提交，客户端尚未读取 | 10/10 读到原成功 | 10/10 读到原成功 |

**只有 C 改变。** 五种故障等权合计 30/50 → 40/50。这个比例不代表线上成功率。旧版调用顺序为「保存 RUNNING → 清空等待快照 → 排队」。新流程先排队，worker 真正接手时检查当前操作、权限、截止时间和持久状态，再执行原有同步结果替换与 resume。C 点的数据库观测从 RUNNING 且无 continuation 变为 WAITING_OPERATION 且有 continuation。D 仍然禁止任意 RUNNING 重放，避免再次触发外部副作用。

测试用可控的执行器队列制造精确的排队和拒绝边界。D 在 RequestOrchestrator.resume 入口截停。反馈分析结果和 HTML 是固定夹具，使用真实任务装配、证据表、文件对象存储、产物复用、报告回执校验、完成判定、Delivery 和 MySQL 事务。没有运行远程分析、真实模型或浏览器。E 模拟客户端未读，未在网络层切断数据库 ACK。A 模拟已有持久反馈证据，不覆盖后台付费作业本身的重做。

直接对两个实验库按报告所属租户复核，旧版 30 成功、20 失败，新版 40 成功、10 失败，错误码均为 RUNNER_LOST。专项结束后两个库都没有残留 QUEUED、WAITING_OPERATION 或 RUNNING 行。两版每条轨迹都只有一个 DONE。成功者恰有一条助手消息，失败者为零。B–E 逐条核对同一报告 ID，未发现第二份 READY HTML。主模型调用均为 0，脚本在发生额外模型调用时会直接报错。该结论限于回执已经足够的交付路径。

**队列拒绝**。旧版首次拒绝就写入 FAILED / QUEUE_FULL，无法进行后续轮询。新版连续拒绝 3 次仍保留等待快照，再收到 5 次相同轮询时只入队 1 次，实际恢复 1 次。初次创建 Run 的队列满处理不变。

[RunService](../../src/main/java/com/tianmu/agent/runtime/RunService.java) 以 Run ID 标记本进程已投递的恢复工作，原有单个待处理操作约束和完整的 expected 操作匹配继续生效。排队时避免重复参加轮询，拒绝、终止、丢弃、关闭和 worker 退出都释放标记。真正运行中的工作仍占用线程池容量。报告与材料协调器共享这一交接路径。[报告协调器](../../src/main/java/com/tianmu/agent/application/FeedbackOperationCoordinator.java) 不再把入队当成交付完成，进度记录由原有终态和丢弃监听器回收。


## 附加验证与复现

### 失败注入与边界

| 检查项 | 新版观察 |
|---|---|
| E2 · 授权、过期和模型 | 不同租户或用户可独立使用同一键。禁止新建时更换模型 ID 仍报冲突。MySQL 对权限收缩且内容变更的请求先报 FORBIDDEN，过期 Run 返回 RUN_NOT_FOUND |
| E2 · 是否重复执行 | 两版独立 SQL 复核各有 200 行 Run，最大 model_calls 为 0，测试库反馈作业表为空。执行器故意不消费，能证明投递次数，无法由此推算真实调用成本 |
| E3 · 时间相同 | 31、32、33、64、65 行的扫描集合分别为 31、32、33、64、65 个不同 ID，无重复 |
| E3 · 动态集合 | 扫描中取消一项、损坏另一项的等待数据后，65 项中其余 63 项可见，修复后下一圈能再看到该项。另测 33 项在首页后注入一次取连接失败，重试仍取第 33 项。较早创建、后进入 WAITING 的任务在回绕及重新打开 writer 后都可见 |
| E4 · 入队后失效 | 取消和权限校验失败均不进入恢复逻辑，无回答。另在内存仓库验证操作自身先过期时保留待处理结果并以 DEADLINE_EXCEEDED 结束 |
| E4 · 写入不确定 | MySQL 触发器拒绝 WAITING 到 RUNNING 的更新后，原 pending 和数据库快照仍在，移除触发器后恰好恢复一次。另用过时的 WAITING 对象模拟提交已成功但本地不知情，权威回读为 RUNNING，终止为 RUNNER_LOST，不再次执行 |
| E4 · 旧租约 | 排队后更换 lease_owner。补测初次复现旧 worker 尝试再次写失败终态并抛 STORAGE_FENCED。修复后丢弃本地记录，待提交终态计数为 0，数据库仍为同一 WAITING 操作，新 writer 接管 |

队列去重集中在 RunService。每个 Run 同时只有一个 pending，工作项还要匹配完整 PendingOperation，含种类、ID 和截止时间。若将来允许一个 Run 有多个独立并发等待项，需要改为按操作分别占用。代价是持久化恢复接手时会多一次仓库读取，未压测数据库负载。既有报告交付校验仍负责检查证据和回执。

### 运行记录

先在原生产代码上跑故障注入，再修改实现。补充实际调度计数和测试清理后，在冻结的旧代码和新代码上用两个全新的独立库复跑，正式数据取自这两次。早期试跑中，旧 writer 构造的对象不能清理已由新 writer 接管的任务，导致残留记录污染下一组。已改为从当前 writer 重读清理，受污染的试跑未纳入对照。核对两版测试源码差异，共用的测试逻辑保持一致，新版增加独立边界用例。

- 旧版对照选取 `memoryCapacity`、`capacity`、`blockedFirstPage`、`rejectThenPollAgain`、`killWriterAtFiveBoundaries`，按目标行为断言 5 项均失败，执行错误和跳过均为 0。
- 新版专项 14 项通过，含内存 2 项与 MySQL 12 项。原有 21 个测试类共 159 项通过。分两次运行，失败、错误、跳过均为 0。
- 旧版 `src/main` 指纹为 `99c1f08fea58bfb4969ca6cc6355496e69e4dcb5f7c2b02c84c31af332700a64`，与 E1 结束时一致。新版为 `0cd17f398fa0ca0c78144119a1de5797b1c6b04ebd6f63ba01a40dd053c96d37`。以 agent 为根，文件内容 CRLF 转 LF 后取 SHA-256，将相对路径、空格、十六进制摘要、换行按路径排序拼接，再取 SHA-256。工作区包含未提交修改，仅检出 Git HEAD 无法复原这次旧版。
- 环境为 Windows、JDK 17.0.17、Maven 3.9.10、Surefire 3.5.3、MySQL 8.0.44、utf8mb4_bin、Flyway 36 项迁移。两版独立编译，正式实验使用离线依赖，调用 Maven test 或编译后的 surefire:test。测试对象目录隔离，派生缓存关闭。

在仓库根目录复跑新版时，先准备可执行迁移和创建触发器的全新、无其他写者的本地 MySQL 测试库，库名以 `_it` 结尾。通过环境提供 `AGENT_JDBC_URL`、`AGENT_DB_USER` 与 `AGENT_DB_PASSWORD`。测试会更新租约并强制结束自己的子进程，只能使用可丢弃的专用库。

```powershell
$env:AGENT_STORAGE_IT = "true"
mvn -B -ntp -f agent/pom.xml "-Dtest=RunAdmissionTest,RunRecoveryIntegrationTest" "-De4.rounds=10" test
Remove-Item Env:AGENT_STORAGE_IT
mvn -B -ntp -f agent/pom.xml "-Dtest=AgentRuntimeTest,ToolSemanticsTest,NativeToolBatchTest,InputValidationRecoveryTest,CompletionRoutingTest,LoopControlTest,TransformHookTest,GovernanceArchitectureTest,FeedbackHttpWorkflowTest,FeedbackPipelineHttpTest,RepresentativeParallelHttpTest,AgentLoopTest,ModelBudgetTest,WatchdogIsolationTest,TerminalRecoveryTest,GovernanceBehaviorBaselineTest,FeedbackPreparationRecoveryTest,FeedbackProgressTest,FeedbackReportAuthorityTest,OperationRegistryTest,FeedbackPreparationTraceTest" test
```

未设置 `AGENT_STORAGE_IT=true` 时，MySQL 类会跳过。`e4.rounds` 默认 1。每次对照使用新的测试库，检查输出中以 E2、E3、E4 开头的行。JSON 的 E3_ties 旧版空对象表示没有运行该组边界测试。E2 的 hits、conflicts、rejections 分母分别为 20，20 次未命中请求使用同一个尚未创建的键。CSV 的 round 从 0 起，has_continuation 用 1 表示存在。

### 验证边界

未跑完整 Maven verify、全量存储门控、Redis、真实付费作业、外部模型、浏览器或线上负载。未在网络层丢弃数据库 ACK，使用事务失败与已提交后的旧内存视图分开验证两种结果。未连续记录每个页内主键、来源版本及外部账单。E3 的覆盖来自去重后的注册集和实际恢复 ID，E4 的调用数来自 Run 计数与禁止模型调用的断言。未做 E5 以后实验或部署。

回退时先停止新投递、确认已接手的 worker 和尚未登记的 WAITING，再恢复旧实现。保留唯一键、等待快照和已有产物。对结果不明的任务先查权威记录，禁止批量把 RUNNING 改回 WAITING。
