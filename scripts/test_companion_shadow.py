import unittest

from companion_shadow import replay, trial


def sample(day=1, hour=10, **changes):
    return dict(dict(at=f"2027-01-{day:02}T{hour:02}:00:00+08:00", finding=1,
                     comment=[3, 30], danmaku=[0, 0], code_error=False,
                     authorized=True, verified=True, muted=False, veto=False), **changes)


class ShadowTest(unittest.TestCase):
    def test_counts_are_distinct_per_source_and_share_is_required(self):
        todos, actions = replay([sample(comment=[2, 2], danmaku=[2, 2]),
                                 sample(comment=[3, 31]), sample(comment=[1, 5], code_error=True)])
        self.assertEqual({1: "verify_only"}, todos)
        self.assertEqual(["silent"] * 3, actions)

    def test_todo_and_delivery_use_separate_evidence(self):
        todos, actions = replay([
            sample(comment=[8, 300]), sample(comment=[3, 100]),
            sample(comment=[11, 30, 0]), sample(comment=[11, 30, 10]),
            sample(2, comment=[15, 30, 11]), sample(2, comment=[15, 30, 12])])
        self.assertEqual({1: "candidate"}, todos)
        self.assertEqual(["silent"] * 3 + ["would_notify", "silent", "would_notify"], actions)
        with self.assertRaises(ValueError):
            replay([sample(comment=[3, 10, 4])])

    def test_retry_and_cooldown_update_one_todo(self):
        first = sample()
        todos, actions = replay([first, first, sample(comment=[4, 30]), sample(comment=[5, 30]),
                                 sample(2, 9, comment=[5, 30]), sample(2, comment=[5, 30])])
        self.assertEqual({1: "candidate"}, todos)
        self.assertEqual(["would_notify", "silent", "silent", "defer", "waiting", "would_notify"], actions)

    def test_revalidate_before_resuming(self):
        for change in (dict(muted=True), dict(authorized=False), dict(verified=False),
                       dict(veto=True), dict(comment=[2, 30])):
            todos, actions = replay([sample(hour=22), sample(2, 8, **change)])
            self.assertEqual(["defer", "cancel"], actions)
            self.assertEqual(bool(todos), "muted" in change or "veto" in change)
        self.assertEqual(["defer", "would_notify"], replay([
            sample(at="2027-01-01T14:00:00Z"), sample(2, 8)])[1])

    def test_reject_ambiguous_input_without_echoing_data(self):
        for row in [sample(comment=[4, 2]), sample(comment=[True, 2]), sample(muted="false"),
                    sample(at="2027-01-01"), sample(text="private"), sample(hour=9)]:
            with self.assertRaisesRegex(ValueError, "^invalid snapshot at line 2$"):
                replay([sample(), row])

    def test_trial_counts_each_candidate_once_and_includes_retry_cost(self):
        rows = [sample(), sample(finding=2), sample(2, comment=[5, 30])]
        labels = [dict(finding=1, result="week2"), dict(finding=2, result="unanswered")]
        result = trial(rows, dict(cost_micros=42000, labels=labels))
        self.assertEqual("unverified", result["recommendation"])
        self.assertEqual([0, 1], result["weekly_adopted"])
        self.assertEqual(42000, result["cost_per_adoption_micros"])
        self.assertEqual(1, result["outcomes"]["unanswered"])
        labels[0]["result"] = "unsupported"
        self.assertIsNone(trial(rows, dict(cost_micros=123, labels=labels))["cost_per_adoption_micros"])
        for invalid in (labels[:1], labels * 2, labels + [dict(finding=3, result="week1")]):
            with self.assertRaises(ValueError):
                trial(rows, dict(cost_micros=0, labels=invalid))

    def test_two_week_recommendations_are_aggregate_only(self):
        rows = [sample(at=f"2020-01-{i:02}T10:00:00+08:00", finding=i) for i in range(1, 11)]
        window = dict(start="2020-01-01T00:00:00+08:00", end="2020-01-15T00:00:00+08:00",
                      consented=True, silent=True, fabricated=False, unauthorized=False)

        def evaluate(results, **changes):
            labels = [dict(finding=i, result=r) for i, r in enumerate(results, 1)]
            return trial(rows[:len(labels)], dict(window=dict(window, **changes), labels=labels, cost_micros=84000))

        valid = ["week1"] + ["declined"] * 6 + ["week2", "inaccurate", "unsupported"]
        result = evaluate(valid)
        self.assertEqual("manual_review", result["recommendation"])
        self.assertEqual(0.8, result["supported_rate"])
        self.assertEqual([1, 1], result["weekly_adopted"])
        self.assertEqual(42000, result["cost_per_adoption_micros"])
        self.assertNotIn("finding", str(result))
        self.assertNotIn("2020", str(result))
        for change in (dict(silent=False), dict(consented=False), dict(unauthorized=True), dict(fabricated=True)):
            self.assertEqual("stop", evaluate(valid, **change)["recommendation"])
        self.assertEqual("incomplete", evaluate(valid, end="2020-01-14T00:00:00+08:00")["recommendation"])
        self.assertEqual("insufficient", evaluate(valid[:-1])["recommendation"])
        self.assertEqual("insufficient", evaluate(["unanswered"] * 10)["recommendation"])
        self.assertEqual("revisit_116", evaluate(["declined"] * 7 + ["unsupported"] * 3)["recommendation"])
        self.assertEqual("interview", evaluate(["declined"] * 10)["recommendation"])
        self.assertEqual("inconsistent_adoption", evaluate(["week2"] * 10)["recommendation"])
        self.assertIsNone(evaluate([])["supported_rate"])
        with self.assertRaises(ValueError):
            evaluate(["week1"] * 10)
        with self.assertRaises(ValueError):
            evaluate(valid, start="2020-01-02T00:00:00+08:00")
        with self.assertRaises(ValueError):
            evaluate(valid, silent="yes")
