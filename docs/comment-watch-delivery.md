# 评论值守送达统计（#57 / #58）

管理员接口 GET /api/admin/comment-watch/monitor 保留原有字段，新增 data.summary.delivery 和 data.rows[].delivery。未开启值守时按 available=false 处理，兼容旧服务时允许 delivery 缺失。页面不得把 null 当 0。采用率继续衡量作者的选择，批准不等于送达。

## 统计定义

同一回复只有一条值守记录。以 UTC 入队时间筛选并换算到站点日期分组，按视频时使用 videoId。失败后重试保留原始入队时间。撤回后再次确认按最新一次入队归组，撤回数表示仍处于撤回状态的唯一回复数，不代表历史点击次数。送达以作者回复写入成功为准，不表示观众已读。

| 字段 | 含义 |
| --- | --- |
| queued | 窗口内有入队记录的唯一回复，含撤回 |
| withdrawn | 已撤回且未再次确认 |
| eligible | 已满 24 小时且未撤回 |
| observing | 未满 24 小时且未撤回，可能已经送达或失败 |
| failed | 当前仍为 FAILED，重新入队后不再计入 |
| sent | 已送达，包括未满观察期与迟到 |
| sentWithin24h | eligible 中在入队后 24 小时内送达，含边界 |
| successRate24h | 100 × sentWithin24h / eligible，保留一位小数，零分母为 null |
| backgroundEstimatedCost | 同窗后台批次按参考单价估算的开销，按批次产生时间分组 |
| backgroundCostPer100Sent | 同窗后台估算 × 100 / sent，零分母为 null |
| previewUsageAvailable、invoiceAvailable | 当前都为 false，试跑用量和实际账单缺失，不计为免费 |

queued = withdrawn + eligible + observing。sent 与 failed 是状态维度，不可与观察期相加。后台成本与入队时间分属两个时间轴，尤其在迁移初期不要将该比值解释为逐条追踪的供应商实际单价。全量汇总先合计分子分母，再计算比率，不能平均行百分比。

## 部署与回退

已有库先核对 P1 迁移，再使用 MySQL CLI 选中目标库执行 deploy/site/migrations/20270101_comment_watch_delivery.sql，最后升级业务服务。新库使用 business-schema.sql。先在隔离环境验证，迁移前备份并评估表变更窗口。新增三个可空时间字段，旧记录没有可靠入队时间，不回填、不计入送达统计。旧版服务可保留新增列回退，混合版本写入可能缺失统计。先核对已发记录再恢复在途任务。

验收样例见 CommentWatchTest.deliveryUsesMatureUniqueRepliesAndSeparatesWithdrawalsAndCosts。5 条中 1 条撤回、1 条观察中、3 条已满期，其中准时 1 条、迟到 1 条、失败 1 条，24 小时成功率 33.3%。

## #59 验收记录方法

使用隔离库、独立 Redis 和测试账号。按 .github/workflows/ci.yml 的 fresh、upgrade 两条路径分别运行 CommentWatchHttpIntegrationTest 和 scripts/comment_watch_ci.py verify。另运行 mvn "-Dtest=CommentWatch*Test" test 覆盖服务层失败重试、暂停与停用。集成测试会清理测试表，禁止接入共享环境。

页面交付后，用测试创作者投稿、测试观众留言，记录提交号、库类型、操作时间与匿名用例编号。逐条核对工作台、接口响应、comment_watch_item 和公开评论下的子回复，保存去标识化录屏。以下为预期，逐项记录实测值。

| 场景 | 核对点 |
|---|---|
| 审批后撤回 | 宽限期内撤回成功，回到 REVIEW，withdrawn_at 有值、send_after 为空，过原定时间后无公开回复 |
| 重新审批 | 只出现最终批准的正文，状态 SENT，重复派送不新增回复 |
| 失败恢复 | 在隔离环境模拟发送失败，核对错误和重试次数，恢复后重试沿用原回复 ID，公开回复仅一条 |
| 暂停 | POST /creator/videos/{videoId}/comment-watch/stop 返回 PAUSED，已批准任务仍会发送。不能用暂停撤销在途回复 |
| 停用 | PUT /creator/videos/{videoId}/comment-watch 提交 `{"enabled":false}`，确认未发送任务变为 INVALID，旧任务重放后无新增公开回复 |

严重误发、重复发布和撤回后发送分别计数，任一非零即暂停试点。接口测试不能替代页面验收。

### 隔离库故障演练

沿用上面的 fresh、upgrade 流程。测试用户需有隔离库的 TRIGGER 权限。CommentWatchHttpIntegrationTest 在同一测试进程中使用独立事务并发审批和派送，按以下步骤核对。

1. 同一条评论并发提交两次相同审批。用临时触发器在写入 SENT 时抛错，验证回复和视频评论计数同时回滚。将计划时间提前以加速测试，每次重放旧失败通知都不能多计一次重试。
2. 第三次失败进入 FAILED。移除触发器后通过接口手动重试，重新创建发送工作线程，核对原回复 ID、父评论、正文、送达时间及唯一一条公开回复。
3. 另批准两条评论并暂停。两个线程对第一条执行相同派送，核对只发布一次。停用后重放第二条的派送和失败通知，核对无回复且状态仍为 INVALID。

这项演练覆盖事务失败和工作线程重建。整机重启、数据库或 Redis 断连恢复、多进程竞争和页面录屏需另行验证。

### 创作者交叉试点

招募 5–8 位同意参与的创作者。按内容类型、长度及需回复比例匹配 A、B 两组各 20 条授权评论。轮换「人工 A → 值守 B」「值守 B → 人工 A」「人工 B → 值守 A」「值守 A → 人工 B」，让两种工具顺序和材料分配尽量均衡。每组从打开列表计时到最后一条处理完成，计入阅读、编辑、审批和纠错，记录中断与漏答。

记录匿名编号、顺序、两组用时、应答数、漏答数、完成情况与异常原因。对两组均完成且人工耗时大于零的参与者，计算（人工耗时 − 值守耗时）/ 人工耗时，报告个人比例的中位数。单列未完成组和原因。中位数低于 25% 时先复盘，未开展试点时不填估算值。
