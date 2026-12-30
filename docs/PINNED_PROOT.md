# Pinned PRoot — build, license, workflow blocker

Goal: `libproot.so` (+ ELF loader) bundled so Slice 0 gate 2 can pass.
No binary is committed: CI builds from pinned, hash-verified source and
stages into `app/src/main/jniLibs/arm64-v8a/` (gitignored) before Gradle.

## Pin (2026-12-29)

| Component | Pin | Source SHA-256 | License |
|---|---|---|---|
| termux/proot | `v5.1.107.106` (tag archive) | `e2c0731f03a8b8812217dd51a08e3cb88586ce96d461d1fd2789050509403cda` | GPL-2.0 (`COPYING`) |
| talloc (static) | `2.6.0` | `26e4cfaaf37ef924b453079fcc08ef5deb612caf6579b11fe29ebedd6f60d93d` | LGPL-3.0-or-later / GPL-3.0 per termux-packages |
| Android NDK | `27.2.12479018` (r27c) | via sdkmanager | — |

Hashes are the ones published in termux/termux-packages
(`packages/proot/build.sh`, `packages/libtalloc/build.sh`, read
2026-12-29); `tools/build-proot.sh` re-verifies both with
`sha256sum -c` before compiling. 5.1.107.106 is the version Termux
currently packages — deliberately not master HEAD (2977dee, 2026-12-28),
which is days old with a fast-moving Dec 22–28 commit burst.

GPL note: distributing the APK distributes GPL-2.0 PRoot. Source offer =
this pin + `tools/build-proot.sh`; keep both in-repo and ship a notices
screen before any public release. PRoot is a compatibility layer, not a
security boundary — broker/policy stay outside it.

## Build design (`tools/build-proot.sh`)

- NDK clang `aarch64-linux-android29` (minSdk 29), `-fPIE -pie`,
  `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`
  (16 KB pages); script fails if any `libproot.so` LOAD segment is not
  16 KB aligned, and prints SHA-256 of both outputs for BUILD_INFO.
- talloc compiled static from the single `talloc.c` (minimal
  `replace.h` shim), so `libproot.so` has no extra runtime deps.
- Loader ships as `libproot-loader.so` beside `libproot.so`: PRoot's
  embedded-loader extraction lands in writable storage where W^X
  forbids exec, so the app sets `PROOT_LOADER=<nativeLibraryDir>/…`
  (Probe.kt). Built with `PROOT_UNBUNDLE_LOADER` placeholder; the env
  var takes precedence at runtime.
- Only local patch: `#define HAS_LOADER_32BIT` removed from `arch.h`
  in the build tree. Guest is pure arm64; target device has no 32-bit
  userspace. 32-bit guest binaries are unsupported.
- `libandroid-shmem` is not linked (no `PROOT_WITH_LIBANDROID_SHMEM`,
  unlike the Termux package): guest SysV shared memory is unsupported
  until that is added static (BSD-3-Clause, v0.7 pin available).
- App side: `android:extractNativeLibs="true"` +
  `packaging.jniLibs.useLegacyPackaging = true` so the installer
  extracts both files to `nativeLibraryDir` (exec-able); without this
  they stay inside the APK and gate 2 cannot exec them.
  `abiFilters = arm64-v8a` only.

## False-green postmortem (2026-12-29, PR #5)

CI run 17 was green with NO PRoot in the APK. Chain: talloc 2.6.0
calls `memset_explicit()` unconditionally, but bionic only
declares/exports it from API 34 and the build targets API 29
(minSdk), so talloc failed to compile; `bash tools/build-proot.sh |
tee` without `pipefail` reported tee's exit 0; the BUILD_INFO
`sha256sum ... | sed` pipeline likewise hid the missing
`libproot.so`/`libproot-loader.so`; the PRoot-less APK uploaded.

Fixes, all fail-closed:

- `tools/build-proot.sh`: `memset_explicit` polyfill (memset +
  compiler barrier, bionic's own shape) in the `replace.h` shim for
  API < 34; `-Werror=implicit-function-declaration` on the talloc
  compile; post-build assertions that both outputs exist/non-empty
  and `libproot.so` has no undefined `memset_explicit` reference.
- Workflow: every run block starts `set -euo pipefail`; PRoot step
  asserts both staged libs; BUILD_INFO asserts both
  `lib/arm64-v8a/libproot*.so` entries are inside the APK before
  hashing; `upload-artifact` uses `if-no-files-found: error`.
- Signing: `apksigner verify` failure fails the job (no `|| true`).
  With the secret keystore set, the cert SHA-256 must match the
  pinned repo variable `TANTO_EXPECTED_CERT_SHA256` (public value,
  owner sets it with the keystore secret) or CI fails. Without a
  secret, builds stay ephemeral but BUILD_INFO records
  `signing=ephemeral-unpinned` and CI warns install-over is NOT
  guaranteed. Partial signing secrets fail instead of falling back.

Note: workflow-file edits cannot go through the GitHub connector
(no `workflows` permission); they land via the signed-in browser.

## Verify

1. CI log: both `sha256sum -c` OK, LOAD alignment `0x4000`, hashes
   and `signing=`/`cert_sha256=` in BUILD_INFO; APK contains
   `lib/arm64-v8a/libproot.so` and
   `lib/arm64-v8a/libproot-loader.so` (asserted in CI).
2. On device: probe log shows `proot: bytes=… loaderBytes=…`,
   `proot-version: exit=0` printing `5.1.107.106`, and
   `proot-child: exit=0` with uid. Anything else = gate 2 FAIL,
   recorded verbatim.
