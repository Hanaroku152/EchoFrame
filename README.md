<div align="center">

# EchoFrame

一个开源视频社区，支持分片投稿、实时弹幕和 AI 观众反馈分析。

[进入网站](https://hanaroku152.github.io/EchoFrame/) · [试用助手](https://hanaroku152.github.io/EchoFrame/#/agent) · [查看 Trace](https://hanaroku152.github.io/EchoFrame/#/trace) · [技术实现](#技术实现) · [本地运行](docs/QUICKSTART.md)

</div>

[![EchoFrame 首页，浏览精选视频与分区推荐](images/readme/home.png)](https://hanaroku152.github.io/EchoFrame/)

## 产品展示

### 在线体验

观众可以浏览视频、发弹幕、参与评论。创作者可以在播放页直接问助手「大家对哪一段有意见？」，再从报告里的时间点和原话回到视频核对。

[打开播放页](https://hanaroku152.github.io/EchoFrame/#/video/1001)，试试 **查询视频弹幕 → 复述上轮结果 → 那前天呢？** 每条回答下方都能打开执行记录。

![播放页右侧的 AI 助手沿用当前视频回答追问](images/readme/watch.png)

网页版提供 12 段视频和 14 段脱敏问答回放，无需登录。投稿、互动、自由提问和生成新报告需要[运行完整网站](docs/QUICKSTART.md#方式三运行完整网站)。

### 追问与追踪

昨天和前天的弹幕都是 **128 条**。助手是复述了旧答案，还是重新查了数据？点开 Trace，可以对比两次请求的视频编号、统计日期和工具返回值。

[![Trace Studio 的执行图、时间线和模型调用详情](images/readme/trace.png)](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=c8f1bf3f81a1b449c0f9b525c43e2c32)

## 技术实现

### 系统架构

Vue 3 前端连接两个 Java 17 服务。视频社区负责内容、互动和权限，Agent 负责多轮决策与工具调用。助手通过业务接口读取授权数据，每轮执行都能按 Trace ID 回查。

```mermaid
flowchart LR
    UI[Vue 3] -->|HTTP| API[视频社区]
    UI -->|WebSocket| WS[Netty 弹幕服务]
    UI -->|HTTP / SSE| Agent[创作者 Agent]
    Agent -->|授权查询| API
    Agent -->|生成与工具选择| LLM[大模型]
    WS --> MQ[RocketMQ]
    MQ -->|批量写入| DB[(MySQL)]
    API --> DB
    API --> Store[(MinIO)]
    DB -->|Canal| Cache[(Redis)]
```

### 视频上传中断后，重试会不会重复合并？

上传会话绑定用户。合并前，服务在短事务里领取 5 分钟租约并递增版本号 `fence`，随后释放数据库锁，在事务外合并对象。提交结果时再次核对版本和租约，防止超时的旧任务覆盖新结果。已完成的请求直接返回原视频地址。

[上传会话实现](src/main/java/com/orangecode/tianmu/application/UploadSessions.java) · [重启、重复合并与跨账号测试](src/test/java/com/orangecode/tianmu/application/UploadSessionsTest.java)

### 为什么弹幕已经飘过，刷新却可能暂时看不到？

RocketMQ 接收消息后，房间广播和数据库写入分别推进。这样可以降低实时展示的等待时间，代价是回看数据可能短暂滞后。消费端按视频分队列、批量落库，按弹幕 ID 校验重复投递。事务提交后，Canal 再更新回看缓存。

[按视频调度](src/main/java/com/orangecode/tianmu/consumer/BulletWriteScheduler.java) · [幂等写入](src/main/java/com/orangecode/tianmu/service/BulletIngestionService.java) · [热门视频与队列满载测试](src/test/java/com/orangecode/tianmu/consumer/BulletWriteSchedulerTest.java)

### 多轮追问时，哪些信息可以复用？

自适应路由把「沿用哪条视频」和「能否沿用查询结果」分开判断。复述前要重新校验权限、目标和上轮凭据。日期改变时只继承视频编号，再取新数据。换页或权限失效后，旧统计不能直接复用。

| 提问 | 执行记录 | 模型调用 |
| --- | --- | ---: |
| 视频 1001 昨天有多少条弹幕？ | [查询 12 月 18 日的统计](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=c8f1bf3f81a1b449c0f9b525c43e2c32) | 2 次 |
| 刚才查的是哪个视频，一共多少条？ | [复用上轮结果](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=46944f4cee1d8559b5ff1a73fedfab53) | 0 次 |
| 那前天呢？ | [保留视频编号，改查 12 月 17 日](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=09fa48af423bc32e1822e275f12ce41b) | 1 次 |
| 那今天呢？ | [提示当天尚未结束](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=3455118fd47b65c7dd99d18dc7951a5a) | 0 次 |

这四条记录来自两组演示会话。仓库默认使用 AI_FIRST，自适应策略需[显式开启](agent/docs/运维与验收手册.md#自适应决策和上下文的本地验收)。

[指代与结果复用](agent/src/main/java/com/tianmu/agent/application/MetricFollowUp.java) · [上下文选择](agent/src/main/java/com/tianmu/agent/model/ContextSelector.java) · [跨页、改期和权限撤回测试](agent/src/test/java/com/tianmu/agent/harness/AdaptiveSpringTest.java)

### 评测结果

本地使用 DeepSeek Flash 验收 Agent v6 RC1。31 个会话共 47 轮，39 轮回答、7 轮澄清、1 轮按预期拒绝越权请求。常规流式回答的首字延迟中位数为 **1.32 秒**，样本量为 29 轮。数据来自录制时的隔离环境，网页回放已加速。

[逐轮记录与统计方法](docs/AGENT_EVALUATION.md) · [离线评测](docs/evaluation/offline-evaluation.md)

## 运行与开发

[快速开始](docs/QUICKSTART.md) · [前端构建](front/README.md#github-pages-静态体验版) · [后端架构](docs/ARCHITECTURE.md) · [Agent 开发](agent/README.md) · [网站部署](deploy/site/README.md)

---

[贡献指南](CONTRIBUTING.md) · [安全反馈](SECURITY.md) · [MIT 许可](LICENSE) · [第三方声明](NOTICE) · [素材来源](front/src/assets/img/home/README.md)

代码采用 MIT 许可。第三方组件、视频、插画和图标保留各自权利。
