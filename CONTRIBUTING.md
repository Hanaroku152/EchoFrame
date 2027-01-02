# 参与 EchoFrame

开发环境对齐 [CI](.github/workflows/ci.yml)，使用 JDK 17、Maven、Node.js 22 和 Python 3.12。先阅读 [快速开始](docs/QUICKSTART.md) 和 [协作规则](AGENTS.md)。目前是预览阶段，接口仍可能调整。

Agent当前跨模块规范与实现范围见[治理入口](agent/docs/Agent架构与工程治理技术设计.md)，协作要求见[开发与维护规范](agent/docs/开发与维护规范.md)。新增或修改文档必须在[文档索引](agent/docs/README.md)分类；修改模块运行参数同步生成配置目录并验证实际消费，历史设计和旧验收不代表当前完成情况。

## 开始一个改动

1. 在 Issue 里说明场景、输入输出、验收条件；较大的接口变更先讨论设计。
2. Fork 仓库，从最新 master 创建 `feat/...`、`fix/...` 或 `docs/...` 分支。
3. 修改一个清晰的范围。新增业务能力优先扩展 Tool/Skill，不把业务 SQL、Prompt 或模型供应商代码塞进循环。
4. 提交 PR，说明行为变化、验证结果、配置或数据库迁移影响。

## 按改动选择验证范围

除前端外，命令均从仓库根目录执行。

| 范围 | 本地开发 | 提交前验证 |
|---|---|---|
| [业务服务](src/AGENTS.md) | 按 [部署说明](docs/DEPLOYMENT.md) 准备隔离服务后运行 `mvn spring-boot:run` | `mvn -B verify`，监听链路另核对 CI 的 watch-http |
| [前端](front/AGENTS.md) | 在 front/ 运行 `npm ci` 和 `npm run serve` | `npm run test:agent`、`npm run build`、`npm run build:pages`，页面改动按 [浏览器回归](docs/browser-regression.md) 验证，涉及界面或交互改动须在 PR 附同场景改前/改后对照截图或录屏动图 |
| [Agent](agent/AGENTS.md) | `mvn -B -f agent/pom.xml package` 后按 [README](README.md) 启动免 Key 演示 | `mvn -B -f agent/pom.xml verify`，再运行下方治理和演示检查 |
| [维护脚本](scripts/AGENTS.md) | 使用合成输入和临时目录 | `python -m unittest discover -s scripts -p "test_*.py"`，完整回归使用 Linux，目录联接用例在 Windows 验证 |

接口变更同步核对调用方和返回值兼容性。PR 说明实际运行的命令、结果与未覆盖场景。

涉及用户可见的界面或交互改动时，请在 PR 描述中直接粘贴同场景、同演示数据、同视口的改前/改后对照图（交互或动效附录屏/动图），不要把截图或录屏提交进代码仓库，上传前确认画面已脱敏；若改动触及 `front/` 但不影响界面表现，请在 PR 勾选或注明“无界面改动”及原因。仓库的 [界面对照提醒工作流](.github/workflows/pr-ui-evidence.yml) 会在 PR 触及 `front/` 且缺少对照媒体与跳过说明时发出非阻塞提醒。

## Agent 模块边界

扩展前阅读 [工程目录与扩展规范](agent/docs/工程目录与扩展规范.md)。

| 改动 | 位置与要求 |
|---|---|
| Skill | `agent/src/main/resources/skills/<name>/`；提供 SKILL.md 和版本元数据 |
| Prompt | `agent/src/main/resources/prompts/`；不在 Java 字符串中堆业务提示词 |
| Tool | `agent/src/main/java/com/tianmu/agent/tool/` 与 resources/tools；声明参数、权限和结果口径 |
| 业务适配器 | `.../adapters/business/`；通过业务接口鉴权、查数，不接受客户端自报身份 |
| Hook/Trace | `.../harness/`；遵守现有执行顺序、错误策略与取消语义 |
| 存储 | `.../adapters/storage/`；注意幂等、拥有者校验、迁移兼容性 |

Skill/Prompt 当前从 classpath 加载，修改后需要构建和重启；不要把热更新当成已有能力。

## 提交前检查

可选的轻量检查用 git hook run pre-commit，需先在仓库根目录运行 git config --get core.hooksPath 确认没有自定义路径，再用 git config --local core.hooksPath .githooks 启用。用 git config --local --unset core.hooksPath 撤销。该设置在同一仓库的工作树间共享。单次运行可用 git -c core.hooksPath=.githooks hook run pre-commit。

Hook 需要 Python 3，检查暂存差异中的空白、冲突标记和暂存版本的敏感内容。私有配置、密钥及 outputs/、var/、work/ 下的本地产物会被拒绝。扫描器跳过二进制和超过 2 MiB 的内容，无法识别所有真实数据。请将原始导出和脱敏标注包保存在仓库外。

```sh
python scripts/test_publication.py
python scripts/check_publication.py
python scripts/check_agent_governance.py
mvn -B verify
mvn -B -f agent/pom.xml verify
python scripts/smoke_demo.py --jar agent/target/operations-agent-0.7.0-SNAPSHOT.jar
git diff --cached --check
```

默认 Maven 会跳过需要 MySQL/Redis 的集成测试。CI 为两个模块分别准备隔离服务，显式打开 `BUSINESS_IT` / `AGENT_STORAGE_IT`，不调用收费模型。重现完整集成测试见 [部署说明](docs/DEPLOYMENT.md)。改动权限、取消、事务或并发边界时，补充有实际失效意义的测试。

真实模型验收单独执行，调用前确认费用和数据范围；不要把模型 Key 放入 PR、日志或测试报告。生成的 fixture、环境文件和运行目录放在仓库之外。

## 贡献授权与交流

提交贡献表示你有权提供这些内容，并同意按本仓库 MIT 许可证分发。保留第三方版权及授权声明，不提交无权分发的视频、截图或数据。

围绕代码和证据讨论，尊重不同经验的贡献者。漏洞请走 [安全反馈](SECURITY.md)，不要在公开 Issue 上传凭据或利用细节。
