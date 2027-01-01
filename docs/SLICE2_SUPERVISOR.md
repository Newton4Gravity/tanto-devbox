# Slice 2 — Supervisor + state

Production supervisor replacing the throwaway Slice 0 probe service
as the long-running owner. Probe stays for its gates; supervisor is
the path Slice 3+ builds on.

## Components

- `SupervisorCore.kt` — pure policy, no Android imports: state
  machine, backoff, lock policy, exit decisions, child resolution,
  log redaction. Every rule unit-tested (`SupervisorTest`).
- `SupervisorStore.kt` — durable state + log under `filesDir/state/`
  (host-only: never bind-mounted into the PRoot guest; guest `/state`
  is the separate `filesDir/guest-state/`)
  (outside any future rootfs). Atomic snapshot save (temp + fsync +
  rename); bounded log (256 KB + one rotation, fsync per line,
  redacted, 500-char line cap); bounded tail reads for UI.
- `SupervisorService.kt` — specialUse FGS. All transitions serialize
  on one executor; child wait/drain threads only post events.
  Generation counter makes stale exit/backoff events no-ops.
- `BootReceiver.kt` — BOOT_COMPLETED / USER_UNLOCKED /
  MY_PACKAGE_REPLACED resume supervision iff desired-running.
- UI: supervisor card (status line, start/stop, refresh, log tail,
  battery-exemption request when not exempt).

## Contract

- **Desired-running is persisted intent**, separate from observed
  state. Only explicit Start/Stop in UI (or notification Stop)
  changes it. Swipe-away, process kill, reboot, and install-over
  preserve it. Terminal failure deliberately leaves it set so boot /
  explicit start retries with a fresh failure budget.
- **States:** IDLE → STARTING → RUNNING → (BACKOFF → STARTING)*,
  STOPPING → IDLE, FAILED (terminal). Illegal transitions are refused
  and logged, never wedged. Recovery after process death claims only
  IDLE or STARTING — never RUNNING for a child it does not own.
- **Child:** PRoot slot (`nativeLibraryDir/libproot.so`, with
  `PROOT_LOADER` when `libproot-loader.so` ships, `PROOT_TMP_DIR`
  under `guest-state/tmp`) when present, else placeholder shell
  (`/system/bin/sh` exec'ing `sleep`, so the supervised pid is the
  sleeper — no orphan grandchild). PRoot guest is a placeholder
  (`-r / -- /system/bin/sleep`) until Slice 3 rootfs.
- **Restart:** backoff 1s doubling to a 60s cap; a ≥60s stable run
  resets the ladder. 10 consecutive failures = FAILED terminal.
- **Locks:** partial wake lock + low-latency wifi lock held only in
  STARTING/RUNNING/BACKOFF; released on stop, terminal failure, and
  service destruction.
- **No orphans:** stop (SIGTERM, SIGKILL after 5s grace), terminal
  failure, and `onDestroy` all destroy the child. Sticky respawn
  re-reads desired state instead of blindly respawning.
- **Exit reasons:** previous-process `ApplicationExitInfo` (API 30+)
  logged once per exit into the durable supervisor log.
- **Duplicate starts** (boot + unlock + sticky + UI racing) are
  no-ops; rapid stop→start defers until the old child finalizes, so
  two children never overlap.

## Gates

JVM (CI `testDebugUnitTest`): backoff sequence + cap, stable-run
reset, lock policy per state, exit-decision matrix incl. terminal
cap and stop-wins, illegal-transition refusal, recovery states,
desired-state round-trip across store instances, corrupt-state safe
default, log bound + redaction + bounded tail, PRoot-slot preference.

On-device (manual, evidence = supervisor log tail + status line):

1. Start → RUNNING placeholder child; kill child pid → BACKOFF →
   RUNNING with restart count incremented, backoff in log.
2. Swipe app away → supervisor keeps running, desired unchanged.
3. Force-stop is *not* a survival case (desired persists but Android
   blocks restart until next explicit launch — record, don't fight).
4. Reboot with desired=running → resumes after unlock; reboot with
   desired=stopped → stays IDLE, no notification.
5. Install-over (same fingerprint) with desired=running → resumes
   via MY_PACKAGE_REPLACED.
6. Stop → IDLE, child gone, notification removed, locks released.
7. Rapid stop/start ×5 → exactly one child at all times, no wedged
   state, stale-exit lines in log are expected and harmless.

## Known limits

- Superseded by Slice 4 (`docs/SLICE4_DAEMON.md`): the supervised
  child is the PRoot daemon guest in the installed Ubuntu rootfs,
  fail-closed on missing rootfs/bootstrap, with stop finalization
  by deadline and recovery reconciliation. The placeholder child
  above is historical.
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is sideload-appropriate;
  Play policy review needed if this ever ships via Play (specialUse
  FGS likewise).
- Log fsync per line favors evidence durability over throughput;
  revisit if the real daemon is chatty (child output is drained into
  the same log).
