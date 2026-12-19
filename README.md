<div align="center">

# EchoFrame

**带有 AI 创作者助手和运行追踪的视频社区**

在播放页追问观众反馈，生成带原话引用的报告。点开一次回答，就能查看助手查了什么、用了多少 Token、时间花在哪里。

[![Build and verify](https://github.com/Hanaroku152/EchoFrame/actions/workflows/ci.yml/badge.svg)](https://github.com/Hanaroku152/EchoFrame/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Java 17](https://img.shields.io/badge/Java-17-orange.svg)](pom.xml)
[![Vue 3](https://img.shields.io/badge/Vue-3-42b883.svg)](front/package.json)

[在线体验](https://hanaroku152.github.io/EchoFrame/) · [个人助手](https://hanaroku152.github.io/EchoFrame/#/agent) · [Trace Studio](https://hanaroku152.github.io/EchoFrame/#/trace) · [追问与追踪](#追问与追踪) · [核心技术](#核心技术) · [系统架构](#系统架构) · [评测结果](#评测结果) · [开发指南](#开发指南)

</div>

![在视频播放页打开个人助手，查看弹幕统计并复述上轮结果](images/readme/watch.png)

## 在线体验

静态体验版内置 12 段视频、14 段脱敏问答和对应的 Trace，无需登录、数据库或模型密钥。

打开 [个人助手](https://hanaroku152.github.io/EchoFrame/#/agent)，依次点击 **查询视频弹幕 → 复述上轮结果 → 那前天呢？**，再点任意回答下的 **查看执行过程**。也可以从 [视频首页](https://hanaroku152.github.io/EchoFrame/) 或 [Trace Studio](https://hanaroku152.github.io/EchoFrame/#/trace) 进入。

> 体验版在浏览器中加速回放 DeepSeek 的实际回复。日期、耗时和用量来自录制当天，业务数据为演示数据。自由提问、生成新报告和真实互动需要[接入完整服务](docs/QUICKSTART.md#方式三运行完整网站)。

<details>
<summary>在本地运行体验版（Node.js 22 或 24 和 npm）</summary>

```bash
git clone --depth 1 https://github.com/Hanaroku152/EchoFrame.git
cd EchoFrame/front
npm ci
npm run build:pages
npm run preview:pages
```

</details>

## 追问与追踪

**同一条视频，两天的弹幕数恰好都是 128。怎么知道助手真的换了日期？**

展开执行图，查看工具调用和最终回复。复述时，助手沿用已经核验的统计结果。改问前天时，它保留视频编号，再按新日期查询。点击下表最后一列，可直接查看每一轮的执行过程。

| 用户提问 | 助手的处理 | 模型请求 | Token | 在线回放 |
| --- | --- | ---: | ---: | --- |
| 视频 1001 昨天有多少条弹幕？ | 读取技能，查询 12 月 18 日的统计 | 2 | 4,319 | [首次查询](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=c8f1bf3f81a1b449c0f9b525c43e2c32) |
| 刚才查的是哪个视频，一共多少条？ | 校验上轮结果，直接复述 | 0 | 0 | [结果复用](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=46944f4cee1d8559b5ff1a73fedfab53) |
| 那前天呢？ | 继承视频 1001，改查 12 月 17 日 | 1 | 2,492 | [变更日期](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=09fa48af423bc32e1822e275f12ce41b) |
| 那今天呢？ | 当天尚未结束，请用户选择完整自然日 | 0 | 0 | [请求澄清](https://hanaroku152.github.io/EchoFrame/#/trace?traceId=3455118fd47b65c7dd99d18dc7951a5a) |

前两行和后两行分别取自两组会话。第二组同样从查询视频 1001 昨天的弹幕数开始。[查看逐轮记录与统计方法](docs/AGENT_EVALUATION.md)

![首次查询的执行图、时间线及模型节点详情，展示工具选择、上下文、响应耗时与 Token 分布](images/readme/trace.png)

<details>
<summary>查看多轮对话和完整服务中的观众反馈报告</summary>

**多轮对话** · 每次回答都能打开对应的执行记录。

![个人助手复用已核验的统计结果](images/readme/chat.png)

**观众反馈报告** · 创作者可在播放页核对原话，预览或下载 HTML 报告。下图来自完整服务。

![创作者在视频旁查看助手生成的反馈报告](images/echoframe-assistant-current.jpg)

</details>

<details>
<summary>查看视频首页、个人空间和手机端</summary>

| 视频首页 | 个人空间 |
| --- | --- |
| ![视频首页与分类推荐](images/readme/home.png) | ![个人空间与作品列表](images/readme/profile.png) |

<p align="center">
  <img src="images/readme/mobile-chat.png" width="34%" alt="手机端多轮对话与追问入口">
  <img src="images/readme/mobile-trace.png" width="34%" alt="手机端执行图和时间线">
</p>

</details>

## 核心技术

| 模块 | 解决的问题 | 实现入口 |
| --- | --- | --- |
| 实时弹幕 | Netty 校验连接和消息。RocketMQ 接收事件后，房间广播和幂等入库分别推进，数据库提交后由 Canal 更新缓存。 | [弹幕链路](docs/ARCHITECTURE.md#弹幕从发送到回看) |
| Agent 执行 | 在直接回答、澄清、复用和调用工具之间选择。每轮检查权限、剩余预算和终止条件。 | [指标追问](#追问与追踪) · [执行循环](agent/src/main/java/com/tianmu/agent/runtime/AgentRuntime.java) |
| 上下文工程 | 根据话题、视频范围和证据充分性选择历史，优先精简可回查的内容。稳定前缀与当前请求分开组织，按段诊断缓存命中。 | [上下文投影](agent/src/main/java/com/tianmu/agent/model/NativeContextProjector.java) · [回放数据](front/src/pages/spans.json) |
| 观众反馈 | 短材料直接阅读，大批量评论与弹幕先聚类选材，再关联回复、核对引用和计数。报告注明采样范围，保留代表性原话。 | [报告流程](docs/ARCHITECTURE.md#观众反馈如何变成报告) |
| 个人记忆 | 用户可查看、修改、忘记或暂停记忆。服务端召回时重新检查来源、版本和授权。 | [写入与召回](docs/ARCHITECTURE.md#记忆如何写入与召回) |
| Trace Studio | 联动执行图、时间线和节点详情。按 Trace ID 查询有权查看的运行，或在浏览器里直接解析 JSON / JSONL。 | [追踪工作台](front/src/views/trace/TraceWorkspace.vue) · [日志解析](front/src/trace/trace-data.mjs) |

## 系统架构

### 视频社区与助手如何协作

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

完整站点通过网关连接业务服务和独立 Agent，静态体验版只读取本地素材与回放记录。Redis、Elasticsearch、Canal 及缓存更新路径见[后端架构](docs/ARCHITECTURE.md#后端架构)。

### 一次请求如何执行

```mermaid
flowchart TD
    Request["消息、当前视频和会话"] --> Scope["校验身份与可访问范围"]
    Scope --> Route{"能否确定处理方式？"}
    Route -->|已有充分依据| Direct["直接回答或复用已核验结果"]
    Route -->|关键条件缺失| Ask["请求澄清"]
    Route -->|需要判断| Prepare["按需识别意图与指代，检查任务条件"]
    Prepare -->|仍有歧义| Ask
    Prepare -->|可以执行| Context["选择相关历史、证据与可用工具"]
    Context --> Model["在预算内请求模型"]
    Model -->|请求工具| Tool["校验权限、参数与剩余预算"]
    Tool -->|允许| Result["执行工具并回填结果"]
    Result --> Context
    Tool -->|越权或预算耗尽| Halt["停止执行并记录原因"]
    Model -->|提交答案| Check["核验答案与证据"]
    Direct --> Check
    Check --> Deliver["交付结果并记录 Trace"]
    Ask --> Deliver
```

图中展示 v6 RC1 验收配置下的主要路径。明确的请求可以跳过部分识别步骤。需要模型判断时，可合并识别任务，随后由服务端校验条件。本次发布只包含候选版本的[评测记录](docs/AGENT_EVALUATION.md)与脱敏回放。服务端使用的策略以[仓库配置](agent/src/main/resources/application.yml)为准。

## 评测结果

在本地用 **DeepSeek Flash** 验收 Agent v6 RC1。31 个会话共 47 轮，39 轮交付答案、7 轮请求补充信息、1 轮按预期拒绝越权访问。73 次模型请求合计使用 **123,772 Token**。

| 流式回答 | 样本 | 首字 P50 | 首字 P95 | 完成 P50 |
| --- | ---: | ---: | ---: | ---: |
| 常规回答 | 29 | 1.322 s | 2.771 s | 1.504 s |
| 长回答 | 6 | 5.910 s | 9.635 s | 13.396 s |

首字从客户端提交请求开始计算。其余 12 轮通过非流式方式交付，未计入首字统计。长回答只有 6 个样本，P95 对应其中最慢的一次。结果仅反映这批演示任务。[验收范围、逐轮用量与局限](docs/AGENT_EVALUATION.md)

## 开发指南

| 目标 | 运行条件 | 说明 |
| --- | --- | --- |
| 回放对话、浏览视频、导入 Trace | 浏览器 | [静态体验版](https://hanaroku152.github.io/EchoFrame/) · [前端开发](front/README.md) |
| 在本地创建和查询 Agent 任务 | JDK 17、Maven 3.6.3+ | [无密钥 Demo](#体验-agent-demo) |
| 单独开发 Trace Studio | Node.js 22、npm | [启动开发服务器](docs/QUICKSTART.md#方式二体验-trace-studio) |
| 配置真实视频社区、模型和存储 | 业务登录、数据库、中间件及模型凭据 | [完整接入指南](docs/QUICKSTART.md#方式三运行完整网站) |

### 体验 Agent Demo

独立 Demo 使用模拟身份、脚本模型和内存存储。可以修改请求并观察任务状态，无需启动视频社区。以下命令从仓库根目录执行。

```bash
mvn -B -f agent/pom.xml package
java -jar agent/target/operations-agent-0.7.0-SNAPSHOT.jar
```

在另一个 Bash 终端中创建任务。

```bash
curl -s -X POST http://127.0.0.1:8201/api/agent/runs \
  -H 'Authorization: Bearer demo-alice' \
  -H 'Content-Type: application/json' \
  -d '{"message":"查询视频1001昨天的弹幕数"}'
```

用返回的 `runId` 替换下面的 `RUN_ID`。如果任务仍在运行，稍后再次查询。

```bash
curl -s -H 'Authorization: Bearer demo-alice' \
  http://127.0.0.1:8201/api/agent/runs/RUN_ID
```

[PowerShell 示例与启动说明](docs/QUICKSTART.md#方式一体验-agent-demo) · [Agent 配置](agent/README.md)

### 接入完整服务

业务服务使用 MySQL、Redis、MinIO、Elasticsearch（IK）、RocketMQ 与 Canal。Agent 持久化使用独立数据库、Redis 和私有对象存储。画面理解另需 FFmpeg、ffprobe 和视觉模型。真实模型调用可能产生费用。

<details>
<summary>展开开发与测试命令</summary>

在仓库根目录验证业务后端与 Agent。

```bash
mvn -B verify
mvn -B -f agent/pom.xml verify
```

进入前端目录后运行测试并构建正式版。

```bash
cd front
npm ci
npm run test:agent
npm run build
```

[GitHub Actions](https://github.com/Hanaroku152/EchoFrame/actions/workflows/ci.yml) 覆盖前端、业务后端、Agent、发布规范与隔离数据库集成测试，不调用付费模型。配置与验证要求见[贡献指南](CONTRIBUTING.md)。

</details>

## 文档导航

| 文档 | 内容 |
| --- | --- |
| [运行与接入](docs/QUICKSTART.md) | 运行方式、Bash / PowerShell 示例、真实模型与完整网站接入 |
| [架构说明](docs/ARCHITECTURE.md) | 业务链路、任务准备、Harness 与反馈处理边界 |
| [前端开发](front/README.md) | 页面、Trace Studio、代理与构建 |
| [离线评测](docs/evaluation/offline-evaluation.md) | 合成材料、报告参数、费用账本、停发与离线入口 |
| [Agent 开发](agent/README.md) | 模型、工具、存储与配置 |
| [Agent 治理与文档索引](agent/docs/README.md) | 当前架构、配置目录、开发维护、验收与独立审查 |
| [网站部署](deploy/site/README.md) / [独立 Agent 部署](deploy/README.md) | 容器与环境配置 |
| [部署参考](docs/DEPLOYMENT.md) | 环境与集成测试 |
| [项目路线图](docs/ROADMAP.md) | 开发方向与待完善能力 |

从源码入手可查看[业务后端](src/) · [前端](front/) · [Agent](agent/) · [脚本](scripts/)。

## 参与贡献

欢迎通过 [Issue](https://github.com/Hanaroku152/EchoFrame/issues) 反馈问题和使用场景，或提交 [Pull Request](https://github.com/Hanaroku152/EchoFrame/pulls) 改进体验、测试与文档。

从默认分支创建工作分支，按 [CONTRIBUTING.md](CONTRIBUTING.md) 完成修改与验证。安全问题请按 [SECURITY.md](SECURITY.md) 反馈。感谢所有[贡献者](https://github.com/Hanaroku152/EchoFrame/graphs/contributors)。

## 许可证与素材

项目代码采用 [MIT License](LICENSE)。第三方组件、视频素材、首页插画与图标保留各自权利。分发前请查看 [NOTICE](NOTICE)、[第三方说明](docs/THIRD_PARTY.md) 与[素材来源](front/src/assets/img/home/README.md)。
