#!/usr/bin/env python3
"""Static guard: persistent signing secrets must never reach PR builds.

Phase A3. Trusted signing events are exactly:
  * push to refs/heads/main, and
  * workflow_dispatch run from refs/heads/main
(both use the workflow file from main, i.e. reviewed code). Every other
event -- pull_request from the same repository or a fork, and
workflow_dispatch from any other ref -- must build/test with ephemeral
signing and must not reference any secret at all.

This is a text-level check (stdlib only, no YAML dependency) over the
one workflow that references signing secrets. It fails closed on shapes
it does not recognise: any `secrets.` reference that is not inside a
step carrying the exact trusted-event `if:` condition is an error, as
is `pull_request_target`, a write permission, or loss of the pinned
certificate-fingerprint verification.

Honest limit: a pull request can edit this script and the workflow
together, so running it inside that PR's own CI only catches accidental
regressions in honest PRs. It is not a substitute for reviewing
workflow diffs / branch protection on main.
"""

import re
import sys
from pathlib import Path

TRUSTED_IF = (
    "github.event_name != 'pull_request' && github.ref == 'refs/heads/main'"
)

# A step starts at a list item under `steps:` (6-space indent in this
# workflow). Step bodies are indented deeper.
STEP_START = re.compile(r"^      - ", re.MULTILINE)


def _steps(text):
    """Yield (start_offset, step_text) for each step block."""
    starts = [m.start() for m in STEP_START.finditer(text)]
    for i, start in enumerate(starts):
        end = starts[i + 1] if i + 1 < len(starts) else len(text)
        yield start, text[start:end]


def _line_no(text, offset):
    return text.count("\n", 0, offset) + 1


def check(text):
    """Return a list of violations (empty == pass)."""
    errors = []

    if "pull_request_target" in text:
        errors.append(
            "pull_request_target trigger present: it runs with base-repo "
            "secrets and must not be used in the signing workflow"
        )

    # Triggers: push limited to main; pull_request and workflow_dispatch
    # are allowed only because secret use is gated per-step below.
    if not re.search(r"^  push:\n    branches: \[main\]$", text, re.MULTILINE):
        errors.append("push trigger is not limited to branches: [main]")
    on_block = re.search(r"^on:\n(.*?)^\S", text, re.MULTILINE | re.DOTALL)
    triggers = (re.findall(r"^  ([a-z_]+):", on_block.group(1),
                           re.MULTILINE) if on_block else [])
    if not triggers:
        errors.append("no on: trigger block found")
    for trigger in triggers:
        if trigger not in ("push", "pull_request", "workflow_dispatch"):
            errors.append(f"unrecognised trigger {trigger!r}: audit it "
                          "against the trusted signing model first")

    # Least-privilege token: read-only, no write grants anywhere.
    if not re.search(r"^permissions:\n  contents: read$", text, re.MULTILINE):
        errors.append("top-level permissions are not exactly contents: read")
    for m in re.finditer(r":\s*write(-all)?\s*$", text, re.MULTILINE):
        errors.append(f"line {_line_no(text, m.start())}: write permission "
                      "granted in signing workflow")

    # Every secret reference must live in a step gated by the exact
    # trusted-event condition. Job-level env / workflow-level env would
    # fall outside any step block and fail here, as intended.
    secret_refs = list(re.finditer(r"secrets\.[A-Z0-9_]+", text))
    if not secret_refs:
        errors.append("no secrets.* references found: trusted signing "
                      "path appears to have been removed")
    steps = list(_steps(text))
    for m in secret_refs:
        owner = None
        for start, step in steps:
            if start <= m.start() < start + len(step):
                owner = step
                break
        if owner is None:
            errors.append(
                f"line {_line_no(text, m.start())}: {m.group(0)} is "
                "outside any step (workflow/job-level env exposes it to "
                "every event, including pull_request)")
            continue
        if f"if: {TRUSTED_IF}" not in owner:
            errors.append(
                f"line {_line_no(text, m.start())}: {m.group(0)} is in a "
                "step without the exact trusted-event gate "
                f"(if: {TRUSTED_IF}); same-repo PRs and dispatch from a "
                "non-main ref must never receive signing secrets")

    # The same-repo carve-out this guard exists to keep out.
    if "head.repo.full_name" in text:
        errors.append("head.repo.full_name condition present: same-repo "
                      "pull requests are unreviewed code and must not "
                      "receive signing secrets")

    # Fingerprint verification for trusted builds must stay fail-closed:
    # pinned expected cert, mismatch exits nonzero.
    for needle, why in (
        ("vars.TANTO_EXPECTED_CERT_SHA256", "pinned expected cert var"),
        ("TANTO_EXPECTED_CERT_SHA256 is not set",
         "fail-closed error when the pin is missing"),
        ('"$CERT_SHA256" != "$EXPECTED_NORM"',
         "cert fingerprint mismatch comparison"),
    ):
        if needle not in text:
            errors.append(f"fingerprint verification weakened: missing "
                          f"{why} ({needle!r})")

    # The guard must run in CI so accidental regressions fail the build.
    if "tools/check_workflow_signing.py" not in text:
        errors.append("workflow does not run tools/check_workflow_signing.py")

    return errors


def main(argv):
    path = Path(argv[1]) if len(argv) > 1 else Path(
        ".github/workflows/android-debug.yml")
    text = path.read_text(encoding="utf-8")
    errors = check(text)
    if errors:
        for e in errors:
            print(f"::error::{path}: {e}")
        return 1
    print(f"{path}: signing-secret guard OK "
          f"({len(re.findall(r'secrets[.][A-Z0-9_]+', text))} secret "
          "references, all behind the trusted-event gate)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
