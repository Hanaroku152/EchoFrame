# 第一轮：工程基线与真实质量标注

这里沿用 JUnit 参数化测试，不增加评测服务或自定义执行框架。

## 文件

- [Echo Dots 8.9 小型验收集](dots-8.9.md)包含 24 个合成场景，覆盖对话、任务、离线投递、追问、记忆与发布确认；[#186 回归核对与发布结论](baselines/dots-186.md)汇总了 #224 / #182 / #184 合并后的确定性回归与暂缓发布门槛。

- [Qwen4 视频运营实测](baselines/qwen4-video-ops.md)记录 11 道弹幕运营问题的本地复测方法、工具调用、耗时及逐题回答。

- [Harness E7–E8 实验报告](baselines/harness-e78.md)、[逐轮性能](baselines/harness-e7.csv)、[报告核对](baselines/harness-e8.csv)和[模型用量](baselines/harness-e8-cost.csv)分开记录策略序列化、部分 Flash 实测与本地固定回复回放。

- [Harness E5–E6 实验报告](baselines/harness-e56.md)、[指标汇总](baselines/harness-e56.json)、[E5 竞争记录](baselines/harness-e5.csv)和[E6 事件对照](baselines/harness-e6.csv)记录取消、真实线程容量、预算恢复和候选正文的交付边界。

- [Harness E2–E4 重构实验](baselines/harness-e234.md)、[指标汇总](baselines/harness-e234.json)和[逐轮崩溃数据](baselines/harness-e4.csv)记录满载重试、等待扫描和报告交付恢复的本地对照。

- [Harness E0/E1 工具执行语义实验](baselines/harness-e01.md)与[逐条对照数据](baselines/harness-e01.csv)记录串并行决策、原生配对、恢复计数和报告交付的本地脚本验证。

- `scenarios.json`：24条业务场景清单，均仍为 draft；不是已通过的真实模型问题集。
- `engineering-cases.json`：其中7条场景的工程 fixture 绑定，逐条声明实际覆盖和未评测内容。
- `manual-case.example.json`：真实素材的标注模板。没有绑定授权素材、数据版本和人工/SQL 对照时，保持 draft。
- `baselines/engineering-v1.json`：2026-10-26 实际运行并核对源码指纹的首份参考结果，7个工程绑定通过；不是业务语义质量成绩。
- `baselines/real-video-v1.md`：服务器现有版本的一次真实视频观测；素材与 SQL 已核对，内容由助手预标注，等待人工复核，不作为候选代码的在线验收。
- `baselines/real-video-v2.md`：架构迭代版本上线后的真实验收；功能链路通过，记录了视频连续运动推断问题，语义状态未通过人工验收。
- `baselines/real-harness-v3.md`：2026-11-01在服务器运行6730009候选与一条线上参照；真实模型/业务接口，记录中文日期丢失约束和空数据报告失败。候选采用隔离内存存储，没有切换线上或声称受控A/B收益。
- `baselines/real-harness-v4.md`：修复日期解释与空反馈报告状态后，同服务器真实复测；中文/ISO日期均与SQL一致、空报告3次保存成功，附497项工程回归与发布边界。
- `../src/test/java/com/tianmu/agent/evaluation/EvaluationBaselineTest.java`：真实 HTTP Controller/任务执行/SSE 链路中的确定性回归。

## 运行

仓库根目录执行，使用 JDK 17 与现有 Maven：

```sh
mvn -B -ntp -f agent/pom.xml -Dtest=EvaluationBaselineTest test
```

或通过原有 `mvn -B -ntp -f agent/pom.xml verify` 一起运行。默认不需要模型 Key、MySQL、Redis 或测试视频，不调用付费模型。测试强制使用 demo profile，并校验身份作用域与绑定声明一致。

报告生成在 `agent/target/evaluation/engineering-baseline.json`。CI 在 Agent job 中留存该文件14天，失败用例也会记录。若编译或 Spring 初始化失败导致报告不存在，应以 CI/JUnit 失败为准，不能沿用上一次报告作为成功结果。即使这7条通过，其他回归失败时整个候选基线仍不合格。

## 实际验证范围

7个绑定覆盖：明确日期的数量、空结果、未指定日期时默认过去7天、页面视频上下文、越权查询、跨账号/跨任务证据隔离，以及受控查询在途取消。终态请求检查 SSE 唯一 DONE。`metric_missing_date` 保留历史场景 ID，当前行为改为 `default_range`；首份 engineering-v1 历史结果不改写。

数字 fixture 只对测试生效：默认值128，评测日的前两天为0。真实 query 适配器通过 `@Primary` 的测试 fixture 替换，生产代码和真实数据库不增加这些分支。日期按本次报告的 `calendar_anchor`（Asia/Shanghai）绑定，避免固定日期在30天窗口外失效。

每条运行记录包含输入、检查范围、未评测项、实际任务条件、终态、trace ID、编排模型次数和耗时。报告保存场景/绑定/测试实现/配置/资源索引的 SHA-256，并记录生产源码/资源/POM 的完整树指纹及 Java/操作系统版本，便于判断两次结果是否来自同一候选基线。耗时是本次 fixture 运行的观测，不是生产容量结论。

`semantic_quality=NOT_ASSESSED`、`provider_usage_state=NOT_APPLICABLE_SCRIPTED_MODEL`：这些测试不衡量真实模型的理解或建议质量，也不把脚本模型的调用次数当成供应商 Token。`passed_checks` 指通过的工程绑定数，不是24条业务场景的完整通过数。

暂未在这7条中执行的项目包括：真实 SQL 对账、持久化澄清续接、重启恢复、排队取消、远端模型取消、视频时间定位、采样偏差解释、完整报告语义和建议有效性。不能通过改写场景状态把这些项目算作已验收。

## 真实样例的下一步

使用模板为场景绑定专用测试素材，至少记录：内容哈希/版本、测试账号作用域引用、数据快照时间与口径、问题原文、正确事实或 SQL 对照、可核对片段时间戳、允许误差、禁止结论和人工复核状态。

真实素材、账号登录凭据与用户原始数据不提交到公共仓库；仓库保存脱敏引用和必要的标注。只有真实运行与复核完成后，才新增独立的真实质量结果，不能覆盖工程 fixture 报告。尚未设置任何自动付费评测入口。
