# 观众反馈主题留出评测（#61）

以下是离线评分协议。尚无获准发布的真实样本或当前模型得分。仓库测试仅使用合成标签。

1. 确认授权范围，私下保留数据来源、版本、授权和抽样记录。选择至少 5 条不同视频、约 200 条评论和弹幕，记录来源比例，纳入声音、节奏、提问、反讽与无明确主题。相同视频的镜像、剪辑副本与数据副本归到同一视频组。
2. 在调参前按视频组固定 dev 与 holdout 名单。仅在 dev 确定主题词表和映射规则。标注员 A、B 独立选取零个或多个主题并核对时间依据，分歧由第三人裁决。发帖时间不可用作播放秒数。将时间依据与原文存在本地受控材料中，不写进评分文件。
3. 每个版本在相同材料上运行，保存提交号、模型、配置及输入版本。只导出脱敏的 JSONL。video 是视频组代号，source 为 comment 或 danmaku，id 在同组同源中唯一。禁止上传原始数据、标注文件、预测结果与真实账号标识。

标注文件每行示例

```json
{"video":"v1","source":"danmaku","id":"d1","split":"holdout","a":["audio"],"b":[],"adjudicated":true,"topics":["audio"]}
```

预测文件每行示例。未归类必须显式填空数组，不能省掉记录。

```json
{"video":"v1","source":"danmaku","id":"d1","topics":[]}
```

```sh
python scripts/test_feedback_holdout.py
python scripts/feedback_holdout.py /private/labels.jsonl /private/predictions.jsonl --split holdout
```

逐条计算主题集合交集、误报、漏报，输出每个主题与微平均精确率和召回率，分母为零时返回 null。单列应有主题但完全未归类的条数。历史声音问题请同时检查 audio 召回和误报，禁止单看覆盖率。用留出集比较基线与候选版，引用准确性、时间点可靠性和授权情况另行人工复核。不能以工具测试通过替代产品验收。
