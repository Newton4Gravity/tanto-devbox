#!/usr/bin/env python3
"""Tests for check_workflow_signing (Phase A3).

Run: python3 -m unittest tools.test_check_workflow_signing
 or: python3 tools/test_check_workflow_signing.py
Fixtures are synthetic; no real secret values appear anywhere.
"""

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_workflow_signing import TRUSTED_IF, check  # noqa: E402

GOOD = f"""name: Android Debug Build
on:
  push:
    branches: [main]
  pull_request:
  workflow_dispatch:

permissions:
  contents: read

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - name: Signing-secret guard
        run: python3 tools/check_workflow_signing.py
      - name: Decode signing keystore (trusted events only)
        if: {TRUSTED_IF}
        env:
          KS_B64: ${{{{ secrets.TANTO_KEYSTORE_B64 }}}}
        run: echo decode
      - name: Build + unit tests (untrusted: ephemeral signing)
        if: github.event_name == 'pull_request' || github.ref != 'refs/heads/main'
        run: gradle :app:assembleDebug
      - name: BUILD_INFO + fingerprint
        env:
          EXPECTED_CERT_SHA256: ${{{{ vars.TANTO_EXPECTED_CERT_SHA256 }}}}
        run: |
          if [ -z "$EXPECTED_CERT_SHA256" ]; then
            echo "::error::secret keystore in use but vars.TANTO_EXPECTED_CERT_SHA256 is not set"
            exit 1
          fi
          if [ "$CERT_SHA256" != "$EXPECTED_NORM" ]; then
            exit 1
          fi
"""


class GuardTest(unittest.TestCase):
    def assertRejected(self, text, needle):
        errors = check(text)
        self.assertTrue(errors, "expected guard to reject this workflow")
        self.assertTrue(any(needle in e for e in errors),
                        f"expected {needle!r} in {errors}")

    def test_trusted_model_passes(self):
        self.assertEqual(check(GOOD), [])

    def test_same_repo_pr_carveout_rejected(self):
        # The pre-A3 shape: same-repo PRs received the keystore.
        bad = GOOD.replace(
            f"if: {TRUSTED_IF}",
            "if: github.event_name != 'pull_request' || "
            "github.event.pull_request.head.repo.full_name == github.repository")
        self.assertRejected(bad, "trusted-event gate")
        self.assertRejected(bad, "head.repo.full_name")

    def test_unconditional_secret_env_rejected(self):
        # The other pre-A3 shape: gradle step env with secrets, no if:.
        bad = GOOD.replace(
            "      - name: Build + unit tests (untrusted: ephemeral signing)\n"
            "        if: github.event_name == 'pull_request' || github.ref != 'refs/heads/main'\n",
            "      - name: Build + unit tests\n"
            "        env:\n"
            "          TANTO_KEYSTORE_PASSWORD: ${{ secrets.TANTO_KEYSTORE_PASSWORD }}\n")
        self.assertRejected(bad, "trusted-event gate")

    def test_dispatch_from_any_ref_rejected(self):
        bad = GOOD.replace(f"if: {TRUSTED_IF}",
                           "if: github.event_name != 'pull_request'")
        self.assertRejected(bad, "trusted-event gate")

    def test_job_level_secret_env_rejected(self):
        bad = GOOD.replace(
            "    runs-on: ubuntu-latest\n",
            "    runs-on: ubuntu-latest\n"
            "    env:\n"
            "      KS: ${{ secrets.TANTO_KEYSTORE_B64 }}\n")
        self.assertRejected(bad, "outside any step")

    def test_pull_request_target_rejected(self):
        bad = GOOD.replace("  pull_request:\n", "  pull_request_target:\n")
        self.assertRejected(bad, "pull_request_target")

    def test_write_permission_rejected(self):
        bad = GOOD.replace("  contents: read\n", "  contents: write\n")
        self.assertRejected(bad, "contents: read")

    def test_unpinned_push_rejected(self):
        bad = GOOD.replace("    branches: [main]\n", "    branches: ['**']\n")
        self.assertRejected(bad, "branches: [main]")

    def test_fingerprint_check_removal_rejected(self):
        bad = GOOD.replace('"$CERT_SHA256" != "$EXPECTED_NORM"',
                           '"$CERT_SHA256" != ""')
        self.assertRejected(bad, "fingerprint verification weakened")

    def test_guard_step_removal_rejected(self):
        bad = GOOD.replace("python3 tools/check_workflow_signing.py",
                           "true")
        self.assertRejected(bad, "does not run")


if __name__ == "__main__":
    unittest.main()
