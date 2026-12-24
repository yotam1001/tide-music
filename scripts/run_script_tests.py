"""Run one shard of the maintainer script tests: run_script_tests.py --shard 1/4

The installer lifecycle tests take a machine-wide setup mutex, so they must never
run side by side on one machine. CI gives each shard its own runner instead.
"""
import argparse
from pathlib import Path
import sys
import unittest

SCRIPTS = Path(__file__).resolve().parent


def flatten(suite):
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            yield from flatten(item)
        else:
            yield item


def discover():
    """Every test, in a stable order that is the same on every runner."""
    root = str(SCRIPTS.parent)
    if root not in sys.path:  # Some tests import the scripts package.
        sys.path.append(root)
    suite = unittest.defaultTestLoader.discover(str(SCRIPTS), pattern="test_*.py")
    return sorted(flatten(suite), key=lambda test: test.id())


def select(tests, index, total):
    """Deal tests out in turn, so each one lands in exactly one shard."""
    return tests[index - 1::total]


def shard(value):
    index, total = (int(part) for part in value.split("/"))
    if not 1 <= index <= total:
        raise ValueError(value)
    return index, total


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--shard", type=shard, default=(1, 1), metavar="INDEX/TOTAL")
    parser.add_argument("--durations", type=int, default=5)
    args = parser.parse_args()
    tests = discover()
    chosen = select(tests, *args.shard)
    print(f"Shard {args.shard[0]}/{args.shard[1]}: {len(chosen)} of {len(tests)} tests.", flush=True)
    runner = unittest.TextTestRunner(durations=args.durations)
    return 0 if runner.run(unittest.TestSuite(chosen)).wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
