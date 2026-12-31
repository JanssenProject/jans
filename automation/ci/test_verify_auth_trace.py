# This software is available under the Apache-2.0 license.
# See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
#
# Copyright (c) 2026, Gluu, Inc.

import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import verify_auth_trace as runner


class TraceContractTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.module = Path(tmp.name)
        self.reports = self.module / "target/surefire-reports"
        self.reports.mkdir(parents=True)

    def report(self, suffix, cases):
        xml = "".join(f'<testcase classname="example.{name}({suffix})" name="test">{result}</testcase>'
                      for name, result in cases)
        (self.reports / f"TEST-TestSuite-{suffix}.xml").write_text(f"<testsuite>{xml}</testsuite>")

    def test_testng_suite_counts_each_class(self):
        self.report("new", [("A", ""), ("B", ""), ("B", "")])
        self.assertEqual(3, runner.verify_reports(self.module, "new", {"A": 1, "B": 2}))

    def test_stale_report_and_other_tests_cannot_hide_missing_cases(self):
        self.report("old", [("A", "")])
        self.report("new", [("A", ""), ("B", ""), ("B", "")])
        with self.assertRaisesRegex(SystemExit, "ran 1 of at least 2"):
            runner.verify_reports(self.module, "new", {"A": 2, "B": 1})

    def test_zero_discovered_tests_fail(self):
        with self.assertRaisesRegex(SystemExit, "ran 0"):
            runner.verify_reports(self.module, "new", {"A": 1})

    def test_skips_and_failures_are_fatal_even_above_minimum(self):
        for result in ("<skipped/>", "<error/>", "<failure/>"):
            with self.subTest(result=result), self.assertRaises(SystemExit):
                self.report("new", [("A", ""), ("A", result)])
                runner.verify_reports(self.module, "new", {"A": 1})

    @patch.object(runner, "verify_reports", return_value=1)
    @patch.object(runner, "maven")
    def test_missing_export_stops_before_lock(self, maven, reports):
        with self.assertRaisesRegex(SystemExit, "did not export"):
            runner.main()
        self.assertNotIn(runner.LOCK, [call.args[0] for call in maven.call_args_list])
