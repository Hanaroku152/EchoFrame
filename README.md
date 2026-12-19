<div align="center">

<a href="https://hanaroku152.github.io/EchoFrame/"><img src="images/readme/echoframe.svg" width="296" alt="EchoFrame"></a>

开源视频社区与创作者 AI 助手。看懂弹幕里的反馈，追踪回答背后的每一步。

[在线体验](https://hanaroku152.github.io/EchoFrame/)　·　[AI 助手](https://hanaroku152.github.io/EchoFrame/#/agent)　·　[Trace Studio](https://hanaroku152.github.io/EchoFrame/#/trace)　·　[系统架构](#系统架构)　·　[快速开始](#快速开始)

</div>

[![EchoFrame 首页，浏览精选视频与分区推荐](images/readme/home.png)](https://hanaroku152.github.io/EchoFrame/)

## 在线体验

[打开播放页](https://hanaroku152.github.io/EchoFrame/#/video/1001)，在视频旁查看助手如何查询弹幕。进入创作者的个人空间，还能浏览同一作者的其他投稿和收藏。

<p align="center">
  <a href="images/readme/watch.png"><img width="54%" src="images/readme/watch.png" alt="播放页与随视频打开的助手"></a>
  <a href="images/readme/profile.png"><img width="44%" src="images/readme/profile.png" alt="个人空间中的投稿与收藏"></a>
</p>

### 创作者助手

**「观众对哪一段有意见？」** 在会话中追问细节，或从反馈报告里的原话和时间点回到视频核对。

<p align="center">
  <a href="images/readme/chat.png"><img width="47%" src="images/readme/chat.png" alt="助手继承上轮视频和日期"></a>
  <a href="images/echoframe-assistant-current.jpg"><img width="51%" src="images/echoframe-assistant-current.jpg" alt="观众反馈报告中的时间点和原话"></a>
</p>

### Trace Studio

从回答下方打开执行记录，查看模型读了哪些上下文、调用了哪些工具，以及首字和后续生成各用了多久。

[![Trace Studio 的执行图、时间线和模型调用详情](images/readme/trace.png)](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=c8f1bf3f81a1b449c0f9b525c43e2c32)

> GitHub Pages 提供 12 段视频和 14 段脱敏问答回放，免登录。自由提问、生成新报告、投稿和互动需要运行完整网站。

## 核心功能

### 🧠 自适应决策与工具调用

> 「刚才查了多少条？」可以复用结果。「那前天呢？」只沿用视频和指标，按新日期重新查询。

- **联合识别** — 用一次模型请求识别主意图、关联任务和缺失信息。服务端校验意图候选和澄清问题，再决定下一步。
- **追问解析** — 先确定用户指的是哪个视频，再判断能否复用结果。复述前重新核对权限、目标和查询凭据，条件不足时向用户澄清。
- **执行预算** — 分别限制工具连续失败次数、模型调用次数和总时长。调用前预留 Token，返回后按实际用量结算。

### 🧩 上下文工程与记忆

> 追问一个概念可能只需要上轮主题，要求逐字复述时则要保留原文。

- **按需选择** — 独立问题跳过历史，追问按需带入主题、示例或原文。无法确认来源时保留可见对话，避免误删依据。
- **动态压缩** — 先为回答留出空间，再按剩余预算精简输入。持久化会话按完整问答对规划历史摘要，遇到轮次缺口就停止。
- **长期记忆** — 跨会话偏好单独管理。即使向量检索命中旧记录，已修改或删除的版本也不能作为当前事实。
- **稳定前缀** — 将固定指令与每轮变化的材料分开组织，增加重复请求命中模型前缀缓存的机会。

### 🎬 视频理解与观众反馈

> 创作者可以从报告里的一个观点，回到观众原话和对应的播放位置。

- **多源取证** — 在授权范围内固定评论和弹幕快照，保留原文、来源与回复关系。视频侧提供采样画面和可选的语音转写。
- **代表材料筛选** — 小批量反馈直接阅读。超出预算时，先聚类和筛选主评论与弹幕，再关联入选评论的回复。
- **报告核验** — 生成报告后核对主题、引用与计数。报告标明采样位置和转写情况，让读者区分观众描述与画面证据。

### 🔍 Trace Studio

> 一次回答慢在哪里？沿着执行时间线，可以把工具等待、模型首字和后续生成分开看。

- **执行链路** — 用 Trace ID 串联任务准备、模型请求、工具调用和结果交付，可切换执行顺序与父子关系。
- **上下文构成** — 选中一次模型请求，查看系统指令、工具定义和会话材料各占多少输入空间。
- **耗时与用量** — 对照首 Token 延迟、后续生成耗时和输入输出 Token 数，定位耗时最长的调用。

### ⚡ 实时弹幕与异步写入

> 房间里的观众可以先看到弹幕，刷新后的回看列表可能稍晚更新。

- **房间广播** — Netty 维护 WebSocket 连接。RocketMQ 接收消息后，房间广播无需等待数据库提交。
- **按视频调度** — 消费端为不同视频分配写入队列，按批次提交，减少热门视频集中写入时的数据库往返。
- **幂等消费** — 写入前按弹幕 ID 核对重复投递。事务提交后，Canal 再将变更同步到 Redis 回看缓存。

### 📦 视频上传与内容检索

> 上传中断可以续传。合并任务超时后，即使旧任务恢复，也不能覆盖新任务的结果。

- **分片续传** — 上传会话绑定用户，记录已完成的分片。重试已完成的合并请求时，直接返回原视频地址。
- **并发合并** — 在短事务内领取租约并递增版本号 `fence`，释放数据库锁后再由 MinIO 合并对象。提交时复查版本与租约。
- **增量索引** — Canal 订阅 MySQL Binlog，异步更新 Elasticsearch 中的视频与用户索引。投稿无需等待索引刷新。

## 系统架构

视频社区采用模块化单体，负责内容、互动和权限。Agent 作为独立服务运行，通过业务接口读取当前用户有权访问的数据。

```mermaid
flowchart LR
    UI["Vue 3 视频社区"] --> Gateway["Nginx"]
    Gateway -->|HTTP| Business["Spring Boot 业务服务"]
    Gateway -->|WebSocket| Live["Netty 弹幕服务"]
    Gateway -->|HTTP / SSE| Agent["Agent 服务"]
    Live --> MQ["RocketMQ"]
    MQ --> Worker["弹幕消费者"]
    Worker --> DB[("业务 MySQL")]
    Business --> DB
    Business --> Media["MinIO 媒体存储"]
    Agent -->|授权工具| Business
    Agent --> Model["模型服务"]
    Agent --> State[("任务与记忆存储")]
    Agent -.-> Trace["Trace 文件或查询服务"]
```

### 前置处理 · 从用户消息到执行任务

常见问答可以直接返回。遇到「那前天呢？」这类追问，助手先确定要沿用哪个视频，再用新日期准备查询任务。

```mermaid
flowchart TB
    Input["用户消息 · 当前页面 · 会话"] --> Scope["校验执行策略与访问范围<br/>加载本轮会话上下文"]
    Scope --> Route{"请求如何处理？"}
    Route -->|DIRECT / FAQ| Direct["直接确认或回答常见问题"]
    Route -->|已绑定的指标追问| Follow["校验视频、日期和上轮凭据<br/>区分复述与改期"]
    Route -->|其他请求| Parse["解析意图与缺失条件<br/>按策略启用联合识别"]
    Follow --> Ready{"任务条件齐全？"}
    Parse --> Ready
    Ready -->|CLARIFY| Clarify["提出澄清问题<br/>用户补充后发起新请求"]
    Ready -->|HARNESS| Task["召回并筛选记忆，组装任务<br/>按需附加已核验的查询结果"]
    Task --> Next["PreparedTask<br/>进入 Harness Loop"]

    classDef preparation fill:#e8f1ff,stroke:#4f7db8,color:#1c3555
    classDef decision fill:#fff4de,stroke:#b99340,color:#58451d
    classDef result fill:#e6f5ef,stroke:#55977d,color:#234b3d
    class Input,Scope,Follow,Parse,Task preparation
    class Route,Ready decision
    class Direct,Clarify,Next result
```

### Harness Loop · 模型决策与工具执行

系统先检查已有证据，能复述已核验的结果时可跳过模型调用。需要新数据时，在轮次、时限和 Token 预算内调用模型和工具。

```mermaid
flowchart TB
    Task["PreparedTask · 已有证据"] --> Initial{"已有结果可交付？"}
    Initial -->|是| Delivery
    Initial -->|否| Context
    subgraph Loop[" "]
        Context["构建本轮上下文<br/>任务、历史、工具与证据"] --> Decision{"模型决策"}
        Decision -->|TOOL| Tools["校验权限与参数<br/>单次或批量执行"]
        Decision -->|CLARIFY| Ask["调用澄清工具"]
        Tools --> Observe["按调用顺序接收结果<br/>更新证据与执行状态"]
        Ask --> Observe
        Decision -->|ANSWER| Check{"核验候选回答与证据"}
        Observe --> Check
        Check -->|继续下一轮| Context
    end
    Check -->|交付或澄清| Delivery["SSE 交付<br/>回答、报告或澄清问题"]
    Check -->|等待| Wait["等待异步操作<br/>完成后恢复任务"]
    Check -->|拒绝| Reject["终止并记录原因"]

    classDef core fill:#f0ecff,stroke:#8971bc,color:#382b59
    classDef tool fill:#e6f5ef,stroke:#55977d,color:#234b3d
    classDef result fill:#e8f1ff,stroke:#4f7db8,color:#1c3555
    class Initial,Context,Decision,Check core
    class Tools,Ask,Observe tool
    class Task,Delivery,Wait,Reject result
    style Loop fill:#fffde7,stroke:#c7bd76,color:#58451d
```

达到轮次上限时，若已有证据且策略允许，系统会禁用工具并请求最终回答。否则任务以 `STEP_LIMIT` 结束。

> 图中包含可选路径。自适应路由、联合识别、动态压缩和稳定前缀默认关闭。持久化会话摘要需要 MySQL。

## 技术栈

| 层次 | 技术 | 用途 |
| --- | --- | --- |
| Web | Vue 3、Vite | 视频社区、助手工作台与 Trace Studio |
| 服务端 | Java 17、Spring Boot | 业务接口、权限校验与 Agent 运行时 |
| 实时通信 | Netty、WebSocket、SSE | 弹幕广播与回答流式交付 |
| 消息与同步 | RocketMQ、Canal | 弹幕异步消费与数据库变更订阅 |
| 数据与检索 | MySQL、Redis、MinIO、Elasticsearch | 业务记录、回看缓存、媒体存储与全文搜索 |
| 模型与视频 | DeepSeek、FFmpeg、ffprobe | 文本推理、视频采样与媒体信息提取 |

## 快速开始

安装 JDK 17 和 Maven 3.6.3+，即可启动 Agent Demo，无需模型密钥或中间件。

```bash
git clone --depth 1 https://github.com/Hanaroku152/EchoFrame.git
cd EchoFrame
mvn -B -f agent/pom.xml package
java -jar agent/target/operations-agent-0.7.0-SNAPSHOT.jar
```

服务默认监听 `127.0.0.1:8201`。要启动完整视频社区，请参阅[完整网站运行指南](docs/QUICKSTART.md#方式三运行完整网站)。

## 项目文档

| 文档 | 内容 |
| --- | --- |
| [快速开始](docs/QUICKSTART.md) | 环境准备、示例请求与本地运行 |
| [系统架构](docs/ARCHITECTURE.md) | 服务边界、业务流程与数据同步 |
| [Agent 开发指南](agent/README.md) | 决策机制、上下文管理与执行流程 |
| [部署指南](deploy/site/README.md) | 站点部署与环境配置 |

## License

代码采用 [MIT License](LICENSE)，第三方组件及素材保留各自权利。参与开发请参阅[贡献指南](CONTRIBUTING.md)。
