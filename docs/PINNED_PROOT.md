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

## BLOCKER: workflow edit cannot go through the connector

The GitHub App has no `workflows` permission (403), so this PR contains
everything except the CI step. Apply this exact diff to
`.github/workflows/android-debug.yml` via the signed-in browser
(after `setup-gradle`, before the keystore step), then CI builds PRoot
on every run:

```diff
       - uses: gradle/actions/setup-gradle@v4
         with:
           gradle-version: '8.9'
+      - name: Build pinned PRoot (arm64-v8a)
+        run: |
+          yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
+            "ndk;27.2.12479018" >/dev/null
+          export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
+          bash tools/build-proot.sh | tee proot-build.log
       - name: Decode signing keystore (same-repo only)
```

And append the PRoot hashes to BUILD_INFO (in the existing
`BUILD_INFO + fingerprint` step, right after the `} > BUILD_INFO.txt`
line):

```diff
           } > BUILD_INFO.txt
+          sha256sum app/src/main/jniLibs/arm64-v8a/libproot.so \
+            app/src/main/jniLibs/arm64-v8a/libproot-loader.so \
+            | sed 's|.*/||' >> BUILD_INFO.txt
```

Until that edit lands, CI stays green but the APK still has no PRoot
and gate 2 reports MISSING — that is expected, not a pass.

## Verify after workflow edit + merge

1. CI log: both `sha256sum -c` OK, LOAD alignment `0x4000`, hashes in
   BUILD_INFO; APK contains `lib/arm64-v8a/libproot.so` and
   `lib/arm64-v8a/libproot-loader.so`.
2. On device: probe log shows `proot: bytes=… loaderBytes=…`,
   `proot-version: exit=0` printing `5.1.107.106`, and
   `proot-child: exit=0` with uid. Anything else = gate 2 FAIL,
   recorded verbatim.
