"""Check that CI shards together run every script test exactly once."""
import argparse
import unittest

import run_script_tests


class ShardTests(unittest.TestCase):
    def test_shards_cover_every_test_once(self):
        tests = [test.id() for test in run_script_tests.discover()]
        self.assertEqual(len(tests), len(set(tests)))
        self.assertFalse([name for name in tests if "_FailedTest" in name])
        for total in range(1, 9):
            dealt = [name for index in range(1, total + 1)
                     for name in run_script_tests.select(tests, index, total)]
            self.assertEqual(sorted(dealt), tests)

    def test_invalid_shards_are_rejected(self):
        self.assertEqual(run_script_tests.shard("2/4"), (2, 4))
        for value in ("0/4", "5/4", "1", "x/4"):
            with self.assertRaises((ValueError, argparse.ArgumentTypeError)):
                run_script_tests.shard(value)


if __name__ == "__main__":
    unittest.main()
