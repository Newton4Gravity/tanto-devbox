# Slice 0 Probe — pre-registered gates (2026-12-28)

Throwaway probe. Fail any gate = Operit2 fork stays daily driver,
spike archived, no sunk-cost continuation. Criteria below are fixed
BEFORE the on-device run; do not move them after seeing results.

## What this PR proves / does not prove
- Proves: W^X exec paths, phantom-child survival harness, battery
  snapshot method, device/SELinux identity recording.
- Does NOT prove PRoot itself until a pinned `libproot.so` (+ loader)
  is bundled. No unverified binary is bundled in this PR: the probe
  reports `proot: MISSING` as a gate FAIL, not a pass. Pinning task:
  build termux/proot from a pinned commit in CI (NDK, static talloc,
  16 KB page alignment), record commit + SHA-256 + license here,
  ship as `app/src/main/jniLibs/arm64-v8a/libproot.so` (+ loader),
  `android:extractNativeLibs` as required. Workflow edit for that
  build step goes through the signed-in browser (GitHub App cannot
  write workflow files).

## Gates
1. **W^X app-private:** direct exec of a file written to `filesDir`
   is recorded verbatim (expected: blocked on targetSdk 35).
   PASS for the design = blocked here AND gate 2 passes; if
   app-private exec unexpectedly works, record it — do not rely on
   it (policy can tighten).
2. **W^X native lib dir:** `libproot.so --version` from
   `nativeLibraryDir` exits 0, and a PRoot child
   (`proot -r / -- /system/bin/id`) exits 0 printing uid.
   FAIL if binary missing, exec denied, or child fails.
3. **System child sanity:** `/system/bin/sh -c 'id; id -Z; uname -a'`
   exits 0; Android build fingerprint + SELinux context recorded.
4. **Phantom survival:** 20 representative sleep children under the
   specialUse FGS, screen off: all 20 alive at 15 min and 60 min
   (heartbeat log `filesDir/probe-heartbeat.log`, 30 s cadence).
   FAIL if any child dies unexplained or service is killed.
   Record `dumpsys activity processes` phantom state if available.
5. **Battery:** snapshot at start/end of the 60 min screen-off run;
   idle drain recorded as %/hr. FAIL if >2x Operit2 baseline on
   same device/conditions (baseline run owed before verdict).
6. **CI:** assembleDebug + unit tests green; artifact size recorded.

## Run procedure (owner, on Pixel 10)
```text
1. Install APK alongside Operit2 (app.tanto.spike). Battery Unrestricted.
2. Open Tanto Spike -> "Run W^X probe". Screenshot/copy log.
3. "Start phantom (20)". Screen off 15 min -> check heartbeat count.
4. Screen off to 60 min total -> check count + battery snapshot.
5. "Stop phantom". Report log + battery % start/end.
```
