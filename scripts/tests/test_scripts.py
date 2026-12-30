"""Tests for the scripts, and the guides' code excerpts. Run: python3 -m unittest discover scripts/tests"""
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import acceptance_summary  # noqa: E402
import check_guides  # noqa: E402
import coverage_check  # noqa: E402
import mutation_summary  # noqa: E402
import nightly_gate  # noqa: E402
import select_tests  # noqa: E402


def tree(files):
    root = Path(tempfile.mkdtemp())
    for rel, text in files.items():
        p = root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(text)
    return root


J = "src/main/java/handbook/"
T = "src/test/java/handbook/"
FIXTURE = {
    J + "common/Backoff.java": "class Backoff {}",
    J + "common/Hook.java": "interface Hook {}",
    J + "common/StallTest.java": "class StallTest { Hook h; }",
    J + "common/structures/SpscRing.java": "class SpscRing {}",
    J + "ex02_spsc/Demo.java": "class Demo { SpscRing r; }",
    J + "ex11_treiber/Treiber.java": "class Treiber { Backoff b; }",
    J + "ex13_msqueue/Queue.java": "class Queue { Hook h; }",
    T + "ex13_msqueue/QueueTest.java": "class QueueTest { StallTest s; }",
    J + "ex25_pipeline/Pipeline.java": "class Pipeline { SpscRing r; }",
    T + "RulesTest.java": "class RulesTest {}",
}


class SelectTests(unittest.TestCase):
    def setUp(self):
        self.root = tree(FIXTURE)

    def sel(self, *files):
        return select_tests.select(list(files), self.root)

    def test_change_inside_one_example_selects_only_it(self):
        s = self.sel(J + "ex11_treiber/Treiber.java")
        self.assertEqual(s["examples"], ["ex11_treiber"])
        self.assertFalse(s["common"])
        self.assertFalse(s["full"])

    def test_example_test_and_guide_changes(self):
        self.assertEqual(self.sel(T + "ex13_msqueue/QueueTest.java")["examples"], ["ex13_msqueue"])
        s = self.sel("docs/ex13_msqueue.md")
        self.assertEqual(s["examples"], [])  # a guide needs no test run
        self.assertFalse(s["common"])

    def test_common_class_selects_common_and_only_its_users(self):
        s = self.sel(J + "common/Backoff.java")
        self.assertTrue(s["common"])
        self.assertEqual(s["examples"], ["ex11_treiber"])

    def test_common_change_reaches_users_through_another_common_class(self):
        # Hook is used by StallTest, and ex13's test uses StallTest.
        s = self.sel(J + "common/Hook.java")
        self.assertEqual(s["examples"], ["ex13_msqueue"])

    def test_structure_change_selects_every_example_using_it(self):
        s = self.sel(J + "common/structures/SpscRing.java")
        self.assertEqual(s["examples"], ["ex02_spsc", "ex25_pipeline"])

    def test_common_test_change_runs_common_only(self):
        s = self.sel(T + "common/BackoffTest.java")
        self.assertTrue(s["common"])
        self.assertEqual(s["examples"], [])

    def test_build_and_selection_changes_run_everything(self):
        for f in ("pom.xml", ".mvn/jvm.config", ".github/workflows/ci.yml", "scripts/select_tests.py"):
            s = self.sel(f)
            self.assertTrue(s["full"], f)
            self.assertEqual(len(s["examples"]), 4)

    def test_other_shared_source_runs_everything(self):
        self.assertTrue(self.sel(J + "RunAll.java")["full"])
        self.assertFalse(self.sel(T + "RulesTest.java")["full"])

    def test_docs_only_change_selects_nothing(self):
        s = self.sel("README.md", "spec/ex01_progress.md", ".github/CODEOWNERS", "")
        self.assertEqual((s["full"], s["common"], s["examples"]), (False, False, []))

    def test_matrix_units(self):
        s = self.sel(J + "common/Backoff.java")
        names = [u["unit"] for u in select_tests.units(s)]
        self.assertEqual(names, ["common", "ex11_treiber"])
        self.assertEqual(select_tests.units(s)[1]["test"], "handbook/ex11_treiber/**")

    def test_cli_formats(self):
        out = io.StringIO()
        with redirect_stdout(out):
            select_tests.main(["--root", str(self.root), "--format", "patterns", J + "ex13_msqueue/Queue.java"])
        self.assertEqual(out.getvalue().strip(), "handbook/ex13_msqueue/**")
        out = io.StringIO()
        with redirect_stdout(out):
            select_tests.main(["--root", str(self.root), "--format", "matrix", J + "ex13_msqueue/Queue.java"])
        self.assertIn('"unit": "ex13_msqueue"', out.getvalue())
        out = io.StringIO()
        with redirect_stdout(out):
            select_tests.main(["--root", str(self.root), J + "ex13_msqueue/Queue.java"])
        self.assertIn('"reason"', out.getvalue())

    def test_deleted_example_selects_no_unit(self):
        self.assertEqual(self.sel(J + "ex99_gone/Old.java")["examples"], [])

    def test_test_side_common_helper_reaches_its_users(self):
        root = tree({**FIXTURE, T + "common/QueueModel.java": "class QueueModel {}", T + "ex11_treiber/TTest.java": "class TTest { QueueModel m; }"})
        s = select_tests.select([T + "common/QueueModel.java"], root)
        self.assertEqual(s["examples"], ["ex11_treiber"])

    def test_script_and_wrapper_changes_run_everything(self):
        for f in ("scripts/coverage_check.py", "scripts/test-example.sh", "mvnw"):
            self.assertTrue(self.sel(f)["full"], f)

    def test_no_examples_dir(self):
        s = select_tests.select(["pom.xml"], Path(tempfile.mkdtemp()))
        self.assertEqual(s["examples"], [])


class CoverageCheck(unittest.TestCase):
    def csv(self, rows):
        d = Path(tempfile.mkdtemp()) / "jacoco.csv"
        d.write_text("GROUP,PACKAGE,CLASS,LINE_MISSED,LINE_COVERED\n" + "\n".join(f"g,{p},C,{m},{c}" for p, m, c in rows))
        return str(d)

    def run_check(self, rows, minimum, prefixes):
        with redirect_stdout(io.StringIO()):
            return coverage_check.check(self.csv(rows), minimum, prefixes)

    def test_passes_at_threshold_and_fails_below(self):
        rows = [("handbook.ex01_progress", 5, 95)]
        self.assertTrue(self.run_check(rows, 0.95, ["handbook.ex01_progress"]))
        self.assertFalse(self.run_check([("handbook.ex01_progress", 6, 94)], 0.95, ["handbook.ex01_progress"]))

    def test_other_packages_do_not_count_and_missing_package_fails(self):
        rows = [("handbook.ex01_progress", 0, 10), ("handbook.ex02_spsc", 90, 10)]
        self.assertTrue(self.run_check(rows, 0.95, ["handbook.ex01_progress"]))
        self.assertFalse(self.run_check(rows, 0.95, ["handbook.ex03_registers"]))

    def test_exclusion_of_structures_from_common(self):
        rows = [("handbook.common", 0, 50), ("handbook.common.structures", 50, 0)]
        self.assertTrue(self.run_check(rows, 0.95, ["handbook.common!handbook.common.structures"]))
        self.assertFalse(self.run_check(rows, 0.95, ["handbook.common"]))

    def test_prefix_does_not_match_sibling_names(self):
        rows = [("handbook.ex1_a", 100, 0), ("handbook.ex1", 0, 10)]
        self.assertTrue(self.run_check(rows, 0.95, ["handbook.ex1"]))


class GuideTests(unittest.TestCase):
    CODE = """class Queue {
  /** Adds. */
  void add() {
    // why
    step(1); // one
    step(2);

    log("// not a comment");
  }
}
"""

    def found(self, excerpt):
        root = tree({J + "ex13_msqueue/Queue.java": self.CODE, "docs/ex13_msqueue.md": "# G\n\n```java\n" + excerpt + "```\n"})
        return check_guides.problems(root)

    def test_excerpt_may_trim_comments_and_indentation(self):
        self.assertEqual(self.found('void add() {\n  step(1);\n  step(2);\n  log("// not a comment");\n}\n'), [])

    def test_left_out_code_must_be_marked(self):
        self.assertEqual(self.found('void add() {\n  ...\n  step(2);\n  // ... the rest\n}\n'), [])
        self.assertEqual(len(self.found("void add() {\n  step(2);\n")), 1)

    def test_changed_code_is_reported_with_guide_and_line(self):
        self.assertIn("ex13_msqueue.md:3: not in the code: step(3);", self.found("step(3);\n")[0])

    def test_text_inside_a_string_is_compared(self):
        self.assertEqual(len(self.found('log("// something else");\n')), 1)

    def test_parts_must_come_from_one_file_in_order(self):
        self.assertIn("in this order", self.found("step(2);\n...\nstep(1);\n")[0])

    def test_fences_that_cannot_be_read_are_reported(self):
        root = tree({J + "ex13_msqueue/Queue.java": self.CODE, "docs/ex13_msqueue.md": ""})
        guide = root / "docs/ex13_msqueue.md"
        for text in ("```java\nnope();\n", "```java\nnope();```\n", "```java \nnope();\n```\n", "  ```java\n  nope();\n  ```\n"):
            guide.write_text(text)
            self.assertEqual(len(check_guides.problems(root)), 1, text)

    def test_every_guide_in_the_repository_shows_the_real_code(self):
        self.assertEqual(check_guides.problems(Path(__file__).resolve().parents[2]), [])



def pit_report(*mutants):
    body = "".join(
        f"<mutation status='{status}'><mutatedClass>{cls}</mutatedClass></mutation>"
        for cls, status in mutants)
    return tree({"pit-x/mutations.xml": f"<mutations>{body}</mutations>"})


class MutationSummaryTest(unittest.TestCase):
    def run_main(self, *args):
        out = io.StringIO()
        with redirect_stdout(out):
            code = mutation_summary.main(list(args))
        return code, out.getvalue()

    def test_counts_per_package_and_survivors_do_not_fail(self):
        root = pit_report(
            ("handbook.ex01_progress.A", "KILLED"), ("handbook.ex01_progress.A$1", "SURVIVED"),
            ("handbook.ex01_progress.B", "TIMED_OUT"), ("handbook.ex01_progress.B", "NO_COVERAGE"),
            ("handbook.ex01_progress.B", "NON_VIABLE"))
        code, out = self.run_main("--expect", "ex01_progress", "--", str(root))
        self.assertEqual(0, code, out)
        self.assertIn("| handbook.ex01_progress | 5 | 1 | 1 | 1 | 1 | 1 | 50% |", out)
        self.assertIn("| **Total** | 5 |", out)

    def test_untrustworthy_reports_fail(self):
        for mutants in (
            (),
            (("handbook.common.A", "NO_COVERAGE"), ("handbook.common.A", "TIMED_OUT")),
            (("handbook.common.A", "KILLED"), ("handbook.common.A", "RUN_ERROR"),
             ("handbook.common.A", "RUN_ERROR")),
        ):
            code, out = self.run_main(str(pit_report(*mutants)))
            self.assertEqual(1, code, out)
            self.assertIn("**Problem:**", out)

    def test_every_mutant_is_in_exactly_one_column(self):
        root = pit_report(("handbook.common.A", "KILLED"), ("handbook.common.A", "MEMORY_ERROR"))
        self.assertIn("| handbook.common | 2 | 1 | 0 | 0 | 0 | 1 | 100% |",
                      self.run_main(str(root))[1])

    def test_tells_the_workflow_whether_the_results_are_complete(self):
        good = pit_report(("handbook.common.A", "KILLED"))
        for root, expected in ((good, "true"), (tree({}), "false")):
            out = Path(tempfile.mkdtemp()) / "out"
            with mock.patch.dict(os.environ, {"GITHUB_OUTPUT": str(out)}):
                self.run_main(str(root))
            self.assertEqual(f"complete={expected}\n", out.read_text())

    def test_missing_report_unit_or_broken_xml_fails(self):
        self.assertEqual(1, self.run_main(str(tree({})))[0])
        root = pit_report(("handbook.common.A", "KILLED"))
        code, out = self.run_main("--expect", "common", "structures", "--", str(root))
        self.assertEqual(1, code)
        self.assertIn("no mutants reported for unit structures", out)
        self.assertNotIn("for unit common", out)
        self.assertEqual(1, self.run_main(str(tree({"a/mutations.xml": "<mutations>"})))[0])


class MutationUnitsTest(unittest.TestCase):
    def test_the_list_leaves_out_examples_that_are_only_a_demo(self):
        root = Path(__file__).resolve().parents[2]
        units = json.loads(subprocess.run(
            [str(root / "scripts/mutation.sh"), "--list"],
            capture_output=True, text=True, check=True).stdout)
        self.assertEqual(["common", "structures"], units[:2])
        for directory in (root / "src/main/java/handbook").glob("ex*"):
            code = [f for f in directory.rglob("*.java")
                    if not f.name.startswith("Demo") and f.name != "package-info.java"]
            self.assertEqual(bool(code), directory.name in units, directory.name)


class NightlyGateTest(unittest.TestCase):
    PATHS = ["src/", "pom.xml"]

    @staticmethod
    def shell(runs, changed=""):
        """runs: (id, conclusion, "Results complete" step conclusion, sha), newest first."""
        def sh(args):
            if args[0] == "git":
                return changed
            url = args[2]
            if "/workflows/" in url:
                return json.dumps({"workflow_runs": [
                    {"id": i, "conclusion": c, "head_sha": sha} for i, c, _, sha in runs]})
            job = next(m for i, _, m, _ in runs if f"/runs/{i}/jobs" in url)
            return json.dumps({"jobs": [{"name": "Summary", "conclusion": "failure", "steps": [
                {"name": "Results complete", "conclusion": job}]}]})
        return sh

    def decide(self, sh, event="schedule"):
        return nightly_gate.decide(event, "o/r", "w.yml", "Summary", "9", self.PATHS, sh)

    def test_manual_runs_are_never_skipped(self):
        self.assertTrue(self.decide(None, "workflow_dispatch")[0])

    def test_skips_docs_only_and_runs_on_code(self):
        runs = [(1, "success", "success", "a" * 40)]
        run, reason = self.decide(self.shell(runs, "docs/testing.md\0pom.xml.bak\0"))
        self.assertFalse(run, reason)
        for changed in ("src/main/java/A.java\0", "README.md\0pom.xml\0"):
            self.assertTrue(self.decide(self.shell(runs, changed))[0], changed)

    def test_skipped_cancelled_and_current_runs_do_not_count_as_tested(self):
        runs = [(9, "success", "success", "9" * 40), (3, "success", "skipped", "3" * 40),
                (2, "cancelled", "success", "2" * 40), (1, "failure", "success", "1" * 40)]
        self.assertEqual(
            "1" * 40, nightly_gate.last_tested("o/r", "w.yml", "Summary", "9", self.shell(runs)))

    def test_runs_when_there_is_no_earlier_run_or_the_lookup_fails(self):
        self.assertTrue(self.decide(self.shell([(1, "success", "skipped", "1" * 40)]))[0])

        def broken(args):
            raise subprocess.CalledProcessError(1, args)

        run, reason = self.decide(broken)
        self.assertTrue(run)
        self.assertIn("could not compare", reason)

    def test_writes_the_output_and_the_reason(self):
        root = Path(tempfile.mkdtemp())
        env = {"GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_OUTPUT": str(root / "out"),
               "GITHUB_STEP_SUMMARY": str(root / "sum")}
        with mock.patch.dict(os.environ, env), redirect_stdout(io.StringIO()):
            self.assertEqual(0, nightly_gate.main(["--workflow", "w", "--marker", "m", "src/"]))
        self.assertEqual("run=true\n", (root / "out").read_text())
        self.assertIn("**Running:**", (root / "sum").read_text())


class AcceptanceSummaryTest(unittest.TestCase):
    ARGS = ["--arch", "x86", "arm", "--seeds", "2", "--demos", "ex01_progress"]
    NAMES = ["verify", "runall", "demo-ex01_progress", "seed-1", "seed-2"]

    def run_main(self, drop=(), fail=()):
        lines = [json.dumps({"arch": a, "name": n, "ok": (a, n) not in fail, "seconds": 2.5,
                             "detail": "seed=2000006; boom" if (a, n) in fail else ""})
                 for a in ("x86", "arm") for n in self.NAMES if (a, n) not in drop]
        root = tree({"acceptance-x/results.jsonl": "\n".join(lines) + "\n"})
        out = io.StringIO()
        with redirect_stdout(out):
            code = acceptance_summary.main(self.ARGS + ["--", str(root)])
        return code, out.getvalue()

    def test_all_passing(self):
        code, out = self.run_main()
        self.assertEqual(0, code, out)
        self.assertIn("| Full test suite, 2 seeds | 2/2 passed | 2/2 passed |", out)
        self.assertIn("1/1, slowest ex01_progress 2.5 s", out)

    def test_complete_means_every_result_exists_passed_or_not(self):
        for drop, fail, expected in (
            ((), {("arm", "seed-2")}, "true"),
            ({("arm", "seed-2")}, (), "false"),
        ):
            out = Path(tempfile.mkdtemp()) / "out"
            with mock.patch.dict(os.environ, {"GITHUB_OUTPUT": str(out)}):
                self.run_main(drop=drop, fail=fail)
            self.assertEqual(f"complete={expected}\n", out.read_text())

    def test_names_the_failing_seed_and_arch(self):
        code, out = self.run_main(fail={("arm", "seed-2")})
        self.assertEqual(1, code)
        self.assertIn("- arm: seed-2: seed=2000006; boom", out)
        self.assertIn("2/2 passed | 1/2 passed", out)

    def test_a_missing_result_is_a_failure(self):
        for name in self.NAMES:
            code, out = self.run_main(drop={("x86", name)})
            self.assertEqual(1, code, name)
            self.assertIn(f"- x86: {name}: no result", out)


class AcceptanceScriptTest(unittest.TestCase):
    def seed_run(self, mvnw_output):
        """Run `acceptance.sh seed 1` in a copy whose mvnw only prints and fails."""
        root = tree({"mvnw": f"#!/bin/sh\necho '{mvnw_output}'\nexit 1\n"})
        (root / "scripts").mkdir()
        script = Path(__file__).resolve().parents[1] / "acceptance.sh"
        (root / "scripts/acceptance.sh").write_text(script.read_text())
        (root / "mvnw").chmod(0o755)
        subprocess.run(["bash", str(root / "scripts/acceptance.sh"), "seed", "1"],
                       capture_output=True, check=False)
        results = root / "acceptance-results/results.jsonl"
        return results.read_text() if results.exists() else ""

    def test_a_failed_download_records_no_result(self):
        for line in ("wget: Failed to fetch https://x/maven.zip", "curl: Failed to fetch x",
                     "Error: Failed to validate Maven distribution SHA-256",
                     "[ERROR] Could not transfer artifact a:b"):
            self.assertEqual("", self.seed_run(line), line)

    def test_a_failing_test_run_is_recorded(self):
        self.assertIn('"ok":false', self.seed_run("[ERROR] Tests run: 3, Failures: 1"))

if __name__ == "__main__":
    unittest.main()
