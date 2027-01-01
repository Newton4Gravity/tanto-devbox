# Slice 4 — Daemon child in the Ubuntu rootfs

The Slice 2 supervisor's supervised child now points at the
installed Slice 3 Ubuntu rootfs via `ProotArgv`, replacing the
placeholder PRoot guest (`-r / -- /system/bin/sleep`). No workflow
change: the existing CI builds PRoot and runs `testDebugUnitTest`.

## Child

`libproot.so -0 --kill-on-exit -r <filesDir/rootfs> -b /dev
-b /proc -b /sys -b <home>:/root -b <workspaces>:/workspaces
-b <guest-state>:/state -b <guest-state/tmp>:/tmp -b <guest-state/cache>:/root/.cache
-w /root -- /bin/sh -c 'echo tanto-daemon-ready; exec /usr/bin/sleep 86400'`

Env is exactly the `ProotArgv` env bootstrap uses (`HOME=/root`,
guest `PATH`, `PROOT_TMP_DIR=<guest-state/tmp>`, `PROOT_LOADER` naming
the shipped loader), so daemon and bootstrap launch the guest
identically except for the guest command. The guest shell execs
sleep, so the guest leader is the sleeper: one supervised tree
(PRoot tracer + guest leader), no shell grandchild. A real daemon
binary replaces the sleeper in a later slice without changing
supervision. The ready line is drained into the supervisor log as
guest evidence.

Lifetime: `--kill-on-exit` SIGKILLs lingering tracees when the
guest leader exits; SIGKILL of the PRoot parent kills tracees via
`PTRACE_O_EXITKILL`. PRoot ignores SIGTERM, so stop is SIGTERM,
then SIGKILL after the 5 s grace (expected path, not an anomaly),
with a finalization deadline 5 s after that: the child-exit event
accelerates stop finalization but never gates it, so STOPPING
cannot wedge. `onDestroy` SIGKILLs directly (no grace window
left). Restart/backoff is unchanged: 1 s doubling to a 60 s cap,
≥60 s stable run resets the ladder, 10 consecutive failures =
FAILED terminal with desired intent left set.

## Fail-closed preflight

Every spawn (initial and backoff restart) re-runs
`ChildResolver.resolveDaemon`. Any missing piece is a named
refusal landing in FAILED — child pid/kind cleared, locks
released, reason in the status-line detail and the log, service
stopped, no backoff loop, and **no placeholder fallback**: a host
shell reporting RUNNING while the Ubuntu daemon cannot start
would be a phantom success. Refusals:

- pinned `libproot.so` missing, or `libproot-loader.so` missing
  (embedded-loader extraction is W^X-blocked);
- Ubuntu rootfs not installed (download+install the pinned pack);
- rootfs `.tanto-pack` marker missing/unreadable, or installed
  pack id != pinned pack id (reinstall the pinned pack);
- guest `/bin/sh` or `/usr/bin/sleep` missing in the rootfs;
- bootstrap marker (`guest-state/bootstrap-v2.done`) missing or stale
  for the pinned pack (run the bootstrap child first);
- host dirs under `filesDir` cannot be created.

Desired intent stays set on refusal, per the Slice 2 contract:
install/bootstrap, then explicit Start (or boot/resume) retries
with a fresh failure budget. Explicit Stop is the only thing that
clears desired intent.

## Recovery, resume, single tree

- A fresh process reconciles persisted state before anything can
  read it as RUNNING: observed state is re-derived (STARTING iff
  desired, else IDLE), child pid/kind are cleared, and the
  reconciled snapshot is persisted. A persisted daemon pid is
  killed only when `/proc/<pid>/cmdline` proves it is this
  daemon's PRoot invocation (proot path + `-r <rootfs>` +
  `--kill-on-exit` + daemon guest command); a reused pid, the
  bootstrap child, or an unreadable cmdline is never touched.
- RESUME / boot / sticky respawn are nudges: ensure running iff
  already desired. A queued resume after an explicit stop is
  ignored and logged; it never writes desired intent.
- Duplicate starts are no-ops; a start during STOPPING records
  intent and runs when the stop finalizes (deferred start), so
  rapid stop/start never runs two children and never drops the
  start. Repeat stop is idempotent.
- Post-fork ownership: anything that throws after
  `ProcessBuilder.start()` (durable-state IO, illegal transition,
  thread start) destroys the just-spawned child before the
  failure/backoff path can respawn. A live owned child found at
  spawn entry is killed and the spawn takes the backoff path.
  Child-exit events are accepted by process identity, so the exit
  a stop is waiting for is never dropped as stale; the generation
  counter only invalidates backoff timers.
- An expected stop exit does not count as a consecutive failure.

## Network / DNS

Unchanged from Slice 3. `INTERNET` remains the hash-scoped
pinned-pack download permission; the daemon slice adds no
permission, no resolver bind, no nameserver env, and no public
DNS default — `/etc/resolv.conf` stays exactly as the pinned pack
shipped it. Resolver choice remains an explicit owner-approved
policy in a later slice. (PRoot is not a security boundary: the
guest shares the app's network identity. Binds are about state
surviving rootfs swaps, not confinement.)

## Also in this slice

`tools/build-proot.sh`: both `llvm-nm | grep` checks now fail
closed. An `llvm-nm` error in an if-condition pipeline read the
same as "pattern absent" and sailed through; nm output is now
captured and its own exit checked before grepping, for both the
embedded-loader symbol check and the `memset_explicit` check.

## Gates

JVM (CI `testDebugUnitTest`, `DaemonChildTest` + `SupervisorTest`):
daemon argv rootfs/binds/`--kill-on-exit`/exec'd guest leader,
no-public-DNS argv+env, each refusal above by name, refusal
lands FAILED with visible reason and no locks, recovery clears
phantom RUNNING/pid/kind, resume-after-stop refusal matrix,
already-active/deferred/recovered start decisions, stop decision
matrix + STOPPING→IDLE, orphan cmdline identity (daemon matches,
bootstrap and reused pid do not), legacy `PLACEHOLDER_SHELL`
persisted state parses and reconciles, plus the Slice 2 backoff/
exit/lock/persistence gates unchanged.

On-device (manual; evidence = supervisor status line + log tail):

1. Fresh install, no pack: Start → FAILED, detail names the
   missing rootfs, pid=-1, no RUNNING at any point, notification
   removed, locks released.
2. Pack installed, bootstrap not run: Start → FAILED naming the
   bootstrap marker. Run bootstrap, Start → RUNNING,
   `tanto-daemon-ready` in the log, guest is the Ubuntu rootfs
   (e.g. `/state` writes survive, `/etc/os-release` is Ubuntu).
3. Kill the daemon child pid → BACKOFF → RUNNING, restart count
   incremented, exactly one PRoot tree at all times.
4. Stop → IDLE within grace+margin (expect the SIGKILL path),
   child tree gone, notification removed. Rapid stop/start ×5 →
   exactly one child, deferred starts run, no wedged STOPPING.
5. Swipe away / kill app process with desired=running → sticky/
   resume respawns one daemon; any orphan from the dead process
   is swept (log line) or already gone. Desired=stopped → stays
   IDLE, queued resume does not resurrect.
6. Reboot desired=running → resumes after unlock into the rootfs
   daemon; desired=stopped → IDLE, no notification.
7. Rootfs rollback/swap while stopped, then Start → daemon runs
   against the swapped rootfs, `/state` + `/workspaces` intact.
   Remove bootstrap marker → Start refuses FAILED by name.
8. Phantom-killer: daemon is a single session tree (PRoot +
   guest leader) for a long run; no orphaned grandchildren after
   stop, kill, or restart.

Not verified by this PR: any on-device gate above, CI result,
and Codex/Koda review of the head. Merge stays the owner's
per-PR word.
