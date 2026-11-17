"""Regression checks for migration leftovers and fail-closed report validation."""
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
import tempfile
import unittest

import summarize_tests as summary


class SummarizeTestsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def pom(self, directory, modules=(), packaging="jar", namespace=True):
        directory.mkdir(parents=True, exist_ok=True)
        ns = ' xmlns="http://maven.apache.org/POM/4.0.0"' if namespace else ""
        children = "".join(f"<module>{module}</module>" for module in modules)
        (directory / "pom.xml").write_text(
            f"<project{ns}><packaging>{packaging}</packaging>"
            f"<modules>{children}</modules></project>", encoding="utf-8")

    def report(self, directory, name="SampleTest", tests=3, content=None):
        target = directory / "target/surefire-reports" / f"TEST-{name}.xml"
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content if content is not None else
                          f'<testsuite tests="{tests}" failures="0" errors="0" skipped="0"/>',
                          encoding="utf-8")
        return target

    def run_cli(self, *options):
        with redirect_stdout(StringIO()), redirect_stderr(StringIO()):
            return summary.main(["--root", str(self.root), *options])

    def test_only_current_reactor_modules_count_even_with_nested_aggregators(self):
        self.pom(self.root, ["core", "nested"], packaging="pom")
        self.pom(self.root / "core")
        self.pom(self.root / "nested", ["leaf"], packaging="pom")
        self.pom(self.root / "nested/leaf", namespace=False)
        self.report(self.root / "core")
        self.report(self.root / "nested/leaf", "LiveIT", tests=2)
        for retired in ["peergrab-domain", "nested/retired", "."]:
            self.report(self.root / retired, "StaleIT", tests=99)
        modules, total, invalid = summary.collect(self.root)
        self.assertEqual({"core", "leaf"}, set(modules))
        self.assertEqual((5, 1, []), (total.tests, total.it_reports, invalid))

    def test_single_module_does_not_scan_unrelated_subdirectories(self):
        self.pom(self.root)
        self.report(self.root, tests=4)
        self.report(self.root / "retired", tests=99)
        self.assertEqual(4, summary.collect(self.root)[1].tests)

    def test_report_archive_without_pom_remains_supported(self):
        self.report(self.root / "core", tests=4)
        self.report(self.root / "api", "LiveIT", tests=2)
        self.assertEqual(6, summary.collect(self.root)[1].tests)
        self.assertEqual(0, self.run_cli("--strict", "--require-it"))

    def test_strict_fails_on_a_broken_report_alongside_successful_integration_tests(self):
        self.report(self.root, "ValidIT", tests=2)
        self.report(self.root, "BrokenIT", content="<testsuite")
        self.assertEqual(1, self.run_cli("--strict", "--require-it"))

    def test_strict_rejects_invalid_counts_and_non_surefire_xml(self):
        self.report(self.root, "ValidIT", tests=2)
        for content in ['<testsuite tests="oops"/>', '<testsuite tests="-1"/>',
                        '<testsuite tests="1" failures="-1"/>', '<unrelated/>']:
            with self.subTest(content=content):
                self.report(self.root, "InvalidIT", content=content)
                self.assertEqual(1, self.run_cli("--strict", "--require-it"))

    def test_strict_requires_executed_tests(self):
        self.assertEqual(1, self.run_cli("--strict"))
        self.report(self.root, tests=0)
        self.assertEqual(1, self.run_cli("--strict"))

    def test_unreadable_module_metadata_is_an_input_error(self):
        self.pom(self.root, ["missing"], packaging="pom")
        self.assertEqual(2, self.run_cli("--strict"))
        (self.root / "pom.xml").write_text("<project", encoding="utf-8")
        self.assertEqual(2, self.run_cli("--strict"))


if __name__ == "__main__":
    unittest.main()
