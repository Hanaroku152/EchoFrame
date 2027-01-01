"""Score de-identified feedback topic predictions. No network or model calls."""
import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path


def index(rows, gold):
    result = {}
    for line, row in enumerate(rows, 1):
        key = tuple(row.get(k) for k in ("video", "source", "id"))
        if (not all(isinstance(v, str) and v.strip() for v in key)
                or key[1] not in {"comment", "danmaku"} or key in result):
            raise ValueError(f"Invalid or duplicate item at row {line}")
        if gold and row.get("split") not in {"dev", "holdout"}:
            raise ValueError(f"Invalid partition at row {line}")
        fields = ("a", "b", "topics") if gold else ("topics",)
        for field in fields:
            values = row.get(field)
            if (not isinstance(values, list)
                    or any(not isinstance(v, str) or not v or v.strip() != v for v in values)
                    or len(values) != len(set(values))):
                raise ValueError(f"Invalid {field} at row {line}")
        if gold and set(row["a"]) != set(row["b"]) and not row.get("adjudicated") is True:
            raise ValueError(f"Unresolved disagreement at row {line}")
        result[key] = row
    return result


def metrics(c):
    tp, fp, fn = c["tp"], c["fp"], c["fn"]
    return dict(tp=tp, fp=fp, fn=fn, precision=tp/(tp+fp) if tp+fp else None,
                recall=tp/(tp+fn) if tp+fn else None)


def score(labels, predictions, split="holdout"):
    gold = index(labels, True)
    pred = index(predictions, False)
    partitions = {}
    for (video, _, _), row in gold.items():
        if partitions.setdefault(video, row["split"]) != row["split"]:
            raise ValueError("Same video in multiple partitions")
    keys = {k for k, r in gold.items() if r["split"] == split}
    if not keys or pred.keys() != keys:
        raise ValueError("Predictions must cover exactly the selected partition")
    counts = defaultdict(Counter)
    overall = Counter()
    missed = 0
    for key in keys:
        expected, actual = set(gold[key]["topics"]), set(pred[key]["topics"])
        missed += bool(expected and not actual)
        for tag in expected | actual:
            kind = "tp" if tag in expected & actual else "fp" if tag in actual else "fn"
            counts[tag][kind] += 1
            overall[kind] += 1
    return dict(split=split, items=len(keys), videos=len({k[0] for k in keys}),
                unclassified_positive_items=missed, micro=metrics(overall),
                topics={tag: metrics(counts[tag]) for tag in sorted(counts)})


def read(path):
    with Path(path).open(encoding="utf-8-sig") as stream:
        return [json.loads(line) for line in stream if line.strip()]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("gold")
    parser.add_argument("predictions")
    parser.add_argument("--split", choices=["dev", "holdout"], default="holdout")
    args = parser.parse_args()
    print(json.dumps(score(read(args.gold), read(args.predictions), args.split),
                     ensure_ascii=False, indent=2))
