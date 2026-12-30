# CI signing model (Phase A3)

The debug APK is signed with a persistent keystore so a new build can
install over the previous one. That keystore and its passwords are
repository secrets (`TANTO_KEYSTORE_B64`, `TANTO_KEYSTORE_PASSWORD`,
`TANTO_KEY_ALIAS`, `TANTO_KEY_PASSWORD`); the expected certificate
SHA-256 fingerprint is the public repo variable
`TANTO_EXPECTED_CERT_SHA256`. Secret values are never printed.

## Trusted vs untrusted events

Signing secrets are available **only** on trusted events, where the
workflow file and the code being built both come from `main`
(reviewed code):

| Event | Signing | Secrets |
|---|---|---|
| `push` to `main` | persistent keystore, fingerprint-pinned | yes |
| `workflow_dispatch` from `main` | persistent keystore, fingerprint-pinned | yes |
| `pull_request` (same repository) | ephemeral | **no** |
| `pull_request` (fork) | ephemeral | **no** |
| `workflow_dispatch` from any other ref | ephemeral | **no** |

A pull request is unreviewed code even when its branch lives in this
repository: its Gradle build scripts, unit tests, and
`tools/build-proot.sh` all execute during the build. Before Phase A3,
same-repository PRs decoded the keystore and the Gradle step received
the keystore passwords in its environment, so any same-repo PR could
have read the persistent signing material. Fork PRs never received
secrets (GitHub withholds them, and the decode step was skipped), but
the Gradle step still referenced the secrets unconditionally.

Consequence, by design: PR and non-`main` dispatch artifacts are
ephemerally signed (`signing=ephemeral-unpinned` in `BUILD_INFO.txt`)
and are **not** guaranteed to install over a persistent-keystore
build. Install-over artifacts come from `main` push/dispatch runs.

## Enforcement

- Every `secrets.*` reference in `.github/workflows/android-debug.yml`
  sits in a step gated by the exact condition
  `github.event_name != 'pull_request' && github.ref == 'refs/heads/main'`.
  The untrusted build step carries no secret environment at all.
- `tools/check_workflow_signing.py` statically validates that shape
  (plus: no `pull_request_target`, push limited to `main`,
  `permissions: contents: read`, fingerprint verification intact) and
  runs as the first CI step. Its tests are in
  `tools/test_check_workflow_signing.py`.
- Trusted builds still fail closed: a keystore without a pinned
  `TANTO_EXPECTED_CERT_SHA256`, or a certificate fingerprint that does
  not match the pin, fails the job.

## Residual risks / owner settings (not changed by this PR)

- A PR can edit the workflow and the guard together; the in-CI guard
  catches accidental regressions, not a malicious diff. Workflow
  changes need human review, and branch protection on `main`
  (required review, no direct pushes) is what makes "code on `main`
  is reviewed" true. Those are repository settings, out of scope here.
- Third-party actions are pinned by major-version tag (`@v4`), not by
  commit SHA; a compromised tag would run in the trusted job. SHA
  pinning is a worthwhile follow-up.
- `actions/checkout` persists the job token by default; it is
  `contents: read` only, which bounds the damage, but
  `persist-credentials: false` would remove it from later steps.
