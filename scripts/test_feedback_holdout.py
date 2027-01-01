import unittest
from feedback_holdout import score


class HoldoutTest(unittest.TestCase):
    def setUp(self):
        self.p = dict(video="v1", source="comment", id="1", topics=["sound"])
        self.g = dict(self.p, a=["sound"], b=["sound"], split="holdout")

    def test_multilabel_and_abstention(self):
        result = score([self.g, dict(self.g, source="danmaku")],
                       [dict(self.p, topics=["sound", "speed"]), dict(self.p, source="danmaku", topics=[])])
        self.assertEqual(result["micro"], dict(tp=1, fp=1, fn=1, precision=.5, recall=.5))
        self.assertEqual(result["unclassified_positive_items"], 1)
        self.assertIsNone(result["topics"]["speed"]["recall"])

    def test_no_leakage(self):
        with self.assertRaisesRegex(ValueError, "multiple partitions"):
            score([self.g, dict(self.g, id="2", split="dev")], [self.p])

    def test_arbitration(self):
        with self.assertRaisesRegex(ValueError, "disagreement"):
            score([dict(self.g, b=[])], [self.p])
        self.assertEqual(score([dict(self.g, b=[], adjudicated=True)], [self.p])["micro"]["tp"], 1)

    def test_missing_extra_duplicate(self):
        for rows in ([], [self.p, self.p], [self.p, dict(self.p, id="3")]):
            with self.assertRaises(ValueError):
                score([self.g], rows)


if __name__ == "__main__":
    unittest.main()
