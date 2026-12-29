"""Checks which commits the secret-scan workflow asks gitleaks to scan.

The run block is taken from the workflow file. The gitleaks download is replaced
by a stub that records its arguments, so no network or gitleaks install is needed.
Run: python -m unittest discover -s .github/tests
"""
import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

WORKFLOW = Path(__file__).resolve().parents[1] / "workflows" / "secret-scan.yml"
ZERO = "0" * 40


def find_bash():
    git = shutil.which("git")
    if os.name == "nt" and git:
        # Use Git's bash. A bare "bash" on Windows can resolve to WSL.
        for parent in Path(git).resolve().parents:
            candidate = parent / "bin" / "bash.exe"
            if candidate.exists():
                return str(candidate)
    return shutil.which("bash")


def run_block():
    text = WORKFLOW.read_text(encoding="utf-8")
    block = textwrap.dedent(text.split("        run: |\n", 1)[1])
    lines = block.splitlines()
    start = next(i for i, line in enumerate(lines) if line.startswith("curl "))
    del lines[start:start + 2]  # the download and its "| tar" continuation
    return "\n".join(lines) + "\n"


class SecretScanRange(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        self.git("init", "-q")
        self.git("-c", "user.name=t", "-c", "user.email=t@example.invalid",
                 "commit", "-q", "--allow-empty", "-m", "base")
        self.head = self.git("rev-parse", "HEAD")
        stub = self.repo / "gitleaks"
        stub.write_bytes(b'#!/bin/sh\necho "$@" > args.txt\n')
        stub.chmod(0o755)

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, check=True,
                              capture_output=True, text=True).stdout.strip()

    def scan(self, pr_base="", push_before=""):
        env = dict(os.environ, PR_BASE=pr_base, PUSH_BEFORE=push_before,
                   GITLEAKS_VERSION="0")
        subprocess.run([find_bash(), "-c", run_block()], cwd=self.repo,
                       env=env, check=True)
        return (self.repo / "args.txt").read_text()

    def test_known_pr_base_scans_only_new_commits(self):
        self.assertIn(f"--log-opts {self.head}..HEAD", self.scan(pr_base=self.head))

    def test_known_push_before_scans_only_new_commits(self):
        self.assertIn(f"--log-opts {self.head}..HEAD", self.scan(push_before=self.head))

    def test_new_branch_scans_everything(self):
        self.assertNotIn("--log-opts", self.scan(push_before=ZERO))

    def test_no_base_scans_everything(self):
        self.assertNotIn("--log-opts", self.scan())

    def test_missing_base_commit_scans_everything(self):
        # The force-push case: "before" is not in the checkout.
        self.assertNotIn("--log-opts", self.scan(push_before="1" * 40))


if __name__ == "__main__":
    unittest.main()
