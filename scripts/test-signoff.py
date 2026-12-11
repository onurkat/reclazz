"""Offline checks for the pull request sign-off gate."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class SignoffTest(unittest.TestCase):
    def test_pull_requests_run_only_the_signoff_job(self):
        workflow = (ROOT / ".github/workflows/build.yml").read_text()
        triggers = workflow.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
        self.assertIn("\n  pull_request:", triggers)
        self.assertIn("\n  workflow_dispatch:", triggers)
        self.assertIn("\npermissions:\n  contents: read\n", workflow)
        jobs = workflow.split("\njobs:\n", 1)[1]
        for job, event in (("dco", "pull_request"), ("build", "workflow_dispatch")):
            self.assertIn(f"\n  {job}:\n    if: github.event_name == '{event}'\n", jobs)
        self.assertIn('bash scripts/check-signoff.sh "$BASE_SHA" "$HEAD_SHA" "$PR_COMMITS"', jobs)

    def test_commit_ranges(self):
        with tempfile.TemporaryDirectory() as directory:
            stub = Path(directory) / "git"
            stub.write_text("""#!/bin/sh
case "$*" in
  'rev-list base..head')
    case "$RANGE" in
      error) exit 2 ;;
      empty) exit 0 ;;
    esac
    printf '%s\\n' first second ;;
  'log -1 --format=%B first') echo 'Signed-off-by: Test <test@example.com>' ;;
  'log -1 --format=%B second')
    if [ "$RANGE" = signed ]; then echo 'Signed-off-by: Test <test@example.com>'; else echo 'No trailer'; fi ;;
  *) exit 90 ;;
esac
""")
            stub.chmod(0o755)
            for case, expected, text in (
                ("signed", 0, "All commits are signed off"),
                ("unsigned", 1, "second has no Signed-off-by"),
                ("error", 1, "Cannot enumerate"),
                ("empty", 1, "Expected commits"),
            ):
                with self.subTest(case=case):
                    result = subprocess.run(
                        ["bash", ROOT / "scripts/check-signoff.sh", "base", "head", "2"],
                        env={**os.environ, "PATH": directory + os.pathsep + os.environ["PATH"], "RANGE": case},
                        capture_output=True, text=True, check=False,
                    )
                    self.assertEqual(expected, result.returncode)
                    self.assertIn(text, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
