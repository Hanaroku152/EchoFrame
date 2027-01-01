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
