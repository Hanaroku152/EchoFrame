# v0.8.0 发布与恢复手册

## 版本记录（未发布）

| 范围 | 证据与边界 |
|---|---|
| 已合入 | [新库与升级库 CI](https://github.com/Hanaroku152/EchoFrame/pull/64)、[送达与成本指标](https://github.com/Hanaroku152/EchoFrame/pull/65)、[离线评分工具](https://github.com/Hanaroku152/EchoFrame/pull/66) |
| 已验证 | [撤回集成测试与 CI](https://github.com/Hanaroku152/EchoFrame/pull/67/checks)覆盖审批、撤回、重放与重新审批。本地新库 86 项、升级库 1 项通过。数据库恢复演练见下文。 |
| 待验收 | [#59](https://github.com/Hanaroku152/EchoFrame/issues/59) 页面对账、恢复录屏和创作者试点，[#60](https://github.com/Hanaroku152/EchoFrame/issues/60) 响应式、键盘交互与双模式构建。按[验收记录方法](comment-watch-delivery.md)补充证据。 |
| 部署 | 暂无本版本生产部署记录。发布后补充环境、时间、提交、镜像摘要与回退版本。 |

P1 反馈复盘保留实验状态，见[路线图](ROADMAP.md)。[免密钥演示](../README.md#在线体验)仅展示静态回放，不能用于验收真实送达。

## 升级前停写与对账

1. 记录当前前后端版本、配置和镜像摘要。暂停审批入口，等待正在执行的请求结束，停止所有业务实例的发送任务。重启时保持 TIANMU_COMMENT_WATCH_ENABLED=false，确认旧实例已退出。关闭工作线程不会清空已批准记录。
2. 在目标业务库执行下列只读查询，保留受控快照。按 reply_id 核对公开回复的父评论、视频和作者，另查已发送但公开记录缺失的条目。已存在回复或状态不明时先查日志和删除记录，禁止直接重发。
3. 在停写窗口备份业务库、核对迁移历史并在独立库试恢复。确认备份可读、可用空间及 DDL 锁等待可接受后再升级。

~~~sql
SELECT i.video_id, i.comment_id, i.state, i.reply_id, i.send_after, i.send_attempts,
       c.comment_id AS published_id, c.parent_comment_id, c.video_id AS published_video, c.user_id
FROM comment_watch_item i
LEFT JOIN comment c ON c.comment_id = i.reply_id
WHERE i.state IN ('APPROVED','FAILED','SENT')
ORDER BY i.video_id, i.comment_id;
~~~

## 迁移与恢复服务

新库使用 [business-schema.sql](../deploy/site/business-schema.sql)。已有库通过 MySQL 客户端选定业务库，按顺序执行尚未应用的脚本。若尚无值守表，先跳过上述值守查询，建表后再核对。

1. [值守基础表](../deploy/site/migrations/20261203_comment_watch.sql)
2. [P1 配置与索引](../deploy/site/migrations/20261218_comment_watch_p1.sql)
3. [送达时间字段](../deploy/site/migrations/20270101_comment_watch_delivery.sql)

任何脚本失败即停止升级，检查实际表结构及失败语句。不要根据 send_after 推算历史送达时间。保持值守关闭启动新版本，核对在途快照、配置和监控。确认允许发送的任务后再恢复开关并重启，最后开放审批。重点核对过期任务是否集中派送，以及每条审批只有一条公开回复。

## 异常回退

发现误发、重复发送或撤回后发送时立即停写并停用全部发送实例，保存故障快照。回到上次验证兼容的前后端镜像和配置，保留三个新增可空列。旧版写入可能缺失送达统计。先在隔离副本验证兼容性，再按上节对账恢复。若必须恢复备份，先恢复到独立库并核对备份后的新增、删除和已发记录，避免覆盖新写入或重复发送。

## 隔离演练记录

基于 8fad762，在断网 MySQL 8.4 中按 [CI 夹具](../scripts/comment_watch_ci.py)构造迁移至 P1 的库。写入一条合成 APPROVED 记录并用 mysqldump --single-transaction 备份。连续执行两次送达迁移，逐次核对视频、评论、状态、回复 ID、毫秒级计划时间和尝试次数均未变化，三个新字段均为空。将备份导入另一空库，复查原记录一致且无 queued_at 列。以上检查通过。尚未演练生产镜像切换、真实流量恢复或跨版本在途派送。
