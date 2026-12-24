import argparse
import json
import unittest
from collections import defaultdict
from pathlib import Path


class Result(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.groups = defaultdict(lambda: {"passed": 0, "failed": 0, "skipped": 0})
        self.cases = []
        self.subtested = set()

    def record(self, test, name, status):
        group = type(test).__name__
        self.groups[group][status] += 1
        self.cases.append({"group": group, "scenario": str(name), "status": status})

    def addSuccess(self, test):
        super().addSuccess(test)
        if test not in self.subtested:
            self.record(test, test._testMethodName, "passed")

    def addSubTest(self, test, subtest, error):
        super().addSubTest(test, subtest, error)
        self.subtested.add(test)
        self.record(test, subtest, "passed" if error is None else "failed")

    def addFailure(self, test, error):
        super().addFailure(test, error)
        self.record(test, test, "failed")

    def addError(self, test, error):
        super().addError(test, error)
        self.record(test, test, "failed")

    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        self.record(test, test, "skipped")


def markdown(groups):
    rows = ["## Lambda 가중치 전환 시험", "", "| 분류 | 통과 | 실패 | 건너뜀 |", "| --- | ---: | ---: | ---: |"]
    rows.extend(f"| {name} | {counts['passed']} | {counts['failed']} | {counts['skipped']} |"
                for name, counts in sorted(groups.items()))
    return "\n".join(rows) + "\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report", required=True, type=Path)
    parser.add_argument("--summary", type=Path)
    args = parser.parse_args()
    suite = unittest.defaultTestLoader.discover(str(Path(__file__).resolve().parent), pattern="test_*.py")
    result = unittest.TextTestRunner(verbosity=2, resultclass=Result).run(suite)
    args.report.write_text(json.dumps({"groups": result.groups, "cases": result.cases}, indent=2), encoding="utf-8")
    if args.summary:
        with args.summary.open("a", encoding="utf-8") as out:
            out.write(markdown(result.groups))
    return 0 if result.testsRun and result.wasSuccessful() else 1


if __name__ == "__main__":
    raise SystemExit(main())
