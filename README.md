<div align="center">

# EchoFrame

一个带 AI 创作者助手的视频社区。在播放页分析评论和弹幕，查看报告引用的观众原话。

[进入网站](https://hanaroku152.github.io/EchoFrame/) · [试用助手](https://hanaroku152.github.io/EchoFrame/#/agent) · [查看 Trace](https://hanaroku152.github.io/EchoFrame/#/trace) · [本地运行](docs/QUICKSTART.md)

</div>

[![EchoFrame 首页，浏览精选视频与分区推荐](images/readme/home.png)](https://hanaroku152.github.io/EchoFrame/)

## 在线体验

[播放一段视频](https://hanaroku152.github.io/EchoFrame/#/video/1001)，打开个人助手，依次选择 **查询视频弹幕 → 复述上轮结果 → 那前天呢？**

体验版无需登录，提供 12 段视频和 14 段录制问答。自由提问和生成反馈报告需要[接入完整服务](docs/QUICKSTART.md#方式三运行完整网站)。

![在播放页打开个人助手，查询弹幕并追问](images/readme/watch.png)

## 追问与追踪

两天的弹幕数恰好都是 **128**。助手真的换了日期吗？点击回答下方的 **查看执行过程**，就能核对查询日期、视频编号和工具返回值。

| 提问 | 执行记录 | 模型调用 |
| --- | --- | ---: |
| 视频 1001 昨天有多少条弹幕？ | [查询 12 月 18 日的统计](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=c8f1bf3f81a1b449c0f9b525c43e2c32) | 2 次 |
| 刚才查的是哪个视频，一共多少条？ | [复用上轮结果](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=46944f4cee1d8559b5ff1a73fedfab53) | 0 次 |
| 那前天呢？ | [保留视频编号，改查 12 月 17 日](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=09fa48af423bc32e1822e275f12ce41b) | 1 次 |
| 那今天呢？ | [提示当天尚未结束](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=3455118fd47b65c7dd99d18dc7951a5a) | 0 次 |

以上记录来自两组演示会话。点击表中链接可直接回放对应的 Trace。

[![Trace Studio 展示执行路径、时间线和节点详情](images/readme/trace.png)](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=c8f1bf3f81a1b449c0f9b525c43e2c32)

## 系统架构

Vue 3 前端连接视频社区和独立的 Java 17 Agent 服务。社区处理视频、评论和实时弹幕，Agent 在用户授权范围内查询数据、生成报告并记录执行过程。

[架构说明](docs/ARCHITECTURE.md) · [前端与体验版构建](front/README.md#github-pages-静态体验版) · [Agent 开发](agent/README.md) · [网站部署](deploy/site/README.md)

## 评测结果

使用 DeepSeek Flash 对 Agent v6 RC1 进行本地验收，31 个会话共 47 轮。助手回答了 39 轮，7 轮请用户补充信息，1 轮按预期拒绝了越权请求。[逐轮记录与统计方法](docs/AGENT_EVALUATION.md) · [离线评测](docs/evaluation/offline-evaluation.md)

---

[贡献指南](CONTRIBUTING.md) · [安全反馈](SECURITY.md) · [MIT 许可](LICENSE) · [第三方声明](NOTICE) · [素材来源](front/src/assets/img/home/README.md)

代码采用 MIT 许可。第三方组件、视频、插画和图标保留各自权利。
