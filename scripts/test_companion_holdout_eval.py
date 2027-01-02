import unittest
from companion_holdout_eval import MAX_ITEM_RETRIES, simulate_backlog_and_grouping


def make_oracle_classifier():
    """Deterministic holdout classifier that reuses prior finding IDs and raises ValueError on poison items."""
    def classify(batch, history):
        if any(item.get("poison") for item in batch):
            raise ValueError("malformed model JSON")
        title_to_fid = {title: fid for fid, title in history.items()}
        by_topic = {}
        skip = []
        for item in batch:
            topic = item.get("topic")
            if not topic:
                skip.append(item["id"])
                continue
            by_topic.setdefault((topic, item.get("signal", "NORMAL")), []).append(item["id"])
        groups = []
        used_priors = set()
        for (topic, signal), ids in by_topic.items():
            prior = title_to_fid.get(topic)
            if prior in used_priors:
                prior = None
            if prior is not None:
                used_priors.add(prior)
            groups.append({"title": topic, "prior": prior, "signal": signal, "ids": ids})
        return groups, skip
    return classify


class CompanionHoldoutEvalTest(unittest.TestCase):
    def test_backlog_latency_cross_batch_reuse_and_poison_cap(self):
        arrivals = []
        fid = 1
        # Round 1: 24 backlogged items across comment & danmaku + 1 poison item + noise
        for i in range(12):
            arrivals.append(dict(id=fid, round=1, source="comment", viewer=f"vc{i}",
                                 text="声音太小听不清", topic="volume"))
            fid += 1
        for i in range(12):
            arrivals.append(dict(id=fid, round=1, source="danmaku", viewer=f"vd{i}",
                                 text="背景音乐太响了", topic="music"))
            fid += 1
        # Inject poison item in round 1
        poison_id = fid
        arrivals.append(dict(id=poison_id, round=1, source="comment", viewer="vp",
                             text="异常格式触发样本", topic="volume", poison=True))
        fid += 1
        # Noise items should be skipped before batching
        for i in range(5):
            arrivals.append(dict(id=fid, round=1, source="danmaku", viewer=f"vn{i}",
                                 text="哈哈哈", topic=""))
            fid += 1
        # Round 2: fresh feedback arrives while round 1 backlog is draining
        for i in range(4):
            arrivals.append(dict(id=fid, round=2, source="comment", viewer=f"vf{i}",
                                 text="字体太小看不清代码", topic="font"))
            fid += 1

        report = simulate_backlog_and_grouping(arrivals, make_oracle_classifier())
        # Poison item retries are strictly capped and never cause service failure
        self.assertEqual(report["service_failures"], 0)
        self.assertEqual(report["exhausted_ids"], [poison_id])
        self.assertEqual(report["retry_counts"][poison_id], MAX_ITEM_RETRIES)
        # Backlog drains within bounded rounds (fresh items never starved by poison isolation)
        self.assertLessEqual(report["p95_fresh_wait_rounds"], 6)
        self.assertLessEqual(report["max_fresh_wait_rounds"], 6)
        # Recurring topics reuse a single finding ID across batches
        self.assertEqual(len(report["topic_finding_sets"]["volume"]), 1)
        self.assertEqual(len(report["topic_finding_sets"]["music"]), 1)
        self.assertEqual(len(report["topic_finding_sets"]["font"]), 1)

    def test_mute_effective_and_weak_evidence_does_not_suppress_strong_feedback(self):
        arrivals = []
        fid = 1
        # Topic A ("volume") has 3 strong votes + mute triggered on 3rd vote, plus 5 more later votes
        for i in range(3):
            arrivals.append(dict(id=fid, round=1, source="comment", viewer=f"va{i}",
                                 text="声音太小", topic="volume", mute_after=(i == 2)))
            fid += 1
        for i in range(3, 8):
            arrivals.append(dict(id=fid, round=2, source="comment", viewer=f"va{i}",
                                 text="还是听不清", topic="volume"))
            fid += 1
        # Topic B ("font") has 3 weak VETO votes + 4 strong NORMAL votes from independent viewers
        for i in range(3):
            arrivals.append(dict(id=fid, round=1, source="comment", viewer=f"vw{i}",
                                 text="好像有点小", topic="font", signal="VETO"))
            fid += 1
        for i in range(4):
            arrivals.append(dict(id=fid, round=2, source="comment", viewer=f"vs{i}",
                                 text="代码字号太小完全看不清", topic="font", signal="NORMAL"))
            fid += 1
        # Topic C ("pace") has ONLY 4 weak VETO votes -> must stay SILENT
        for i in range(4):
            arrivals.append(dict(id=fid, round=1, source="comment", viewer=f"vp{i}",
                                 text="可能有点快", topic="pace", signal="VETO"))
            fid += 1
        # Chatter noise must not dilute audience or suppress valid findings
        for i in range(30):
            arrivals.append(dict(id=fid, round=1, source="comment", viewer=f"vn{i}",
                                 text="66666", topic=""))
            fid += 1

        report = simulate_backlog_and_grouping(arrivals, make_oracle_classifier())
        vol_id = report["topic_finding_sets"]["volume"][0]
        font_id = report["topic_finding_sets"]["font"][0]
        pace_id = report["topic_finding_sets"]["pace"][0]

        # Muted finding stays MUTED even with 5 more votes in round 2
        self.assertEqual(report["notifications"][vol_id], "MUTED")
        # Weak VETO votes do NOT suppress strong independent evidence on font
        self.assertEqual(report["notifications"][font_id], "NOTIFY")
        # Weak-only VETO votes never trigger a notification
        self.assertEqual(report["notifications"][pace_id], "SILENT")


if __name__ == "__main__":
    unittest.main()
