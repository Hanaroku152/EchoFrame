# 单视频反馈复盘接口（#62，实验）

从当前用户的报告链接取得 `/api/agent/runs/{runId}/reports/{artifactId}`。以下路径均追加在该链接后。请求沿用报告的 Bearer 凭证，要求运行记录归属、报告可读且当前具有该视频的创作者权限。响应禁止缓存。

| 请求 | 行为 |
|---|---|
| GET /timeline | 读取报告中各主题的代表证据及当前标记 |
| PUT /timeline/{entryId} | 发送 JSON 如 `{"mark":"WORTH_EDITING"}`，覆盖单条标记，返回更新后的完整时间轴 |

返回的 videoId 为字符串。timed 按 playbackMs 升序，只有带有效播放位置、且落在已知视频时长内的弹幕可回跳。0 是有效起点。播放器使用毫秒除以 1000 后的秒数。wholeVideo 的 playbackMs 为空，包含评论、时间缺失或越界的弹幕。禁止从正文、发帖时间或截图时间推算位置。

两个数组共用以下字段。

| 字段 | 用途 |
|---|---|
| id | 作为 entryId 原样传回，标记范围限定在当前报告 |
| topicId、topic | 报告主题标识和标题 |
| source、evidenceId | COMMENT 或 DANMAKU，以及报告内的证据标识 |
| quote、excerpt | 报告保存的脱敏引文，excerpt 为真时显示“节选”。按纯文本渲染 |
| mark | 初始未标记，WORTH_EDITING 值得修改，IRRELEVANT 无关，INSUFFICIENT_EVIDENCE 证据不足 |

时间轴反映报告生成时的代表样本，不含未归类样例，不保证原帖仍可见。报告未就绪或已失效时不可复盘。标记不修改报告、视频或评论，不触发发帖。MySQL 模式由 Agent 的 V37 迁移建表，仅保存关联键和标记。内存模式最多保留 1000 份报告的标记，重启或淘汰后丢失。

在 #52 接入前，保留实验状态。推广前还需按 #61 做引用回查和时间抽查，对照定位耗时、召回与精确率。
