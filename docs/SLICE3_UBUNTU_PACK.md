# Slice 3 — Ubuntu pack + PRoot argv + bootstrap child

Pinned slim Ubuntu 24.04 rootfs, fetched on-device, verified,
atomically swapped in, and bootstrapped by a child that is not the
daemon. Builds on Slice 2 supervisor (state outside rootfs) and the
pinned PRoot (`docs/PINNED_PROOT.md`). No workflow change: the
existing CI already builds PRoot and runs `testDebugUnitTest`.

## Pin (2026-12-29)

| Field | Value |
|---|---|
| Pack | Ubuntu Base 24.04.5 arm64 (current 24.04 point release at pin time) |
| File | `ubuntu-base-24.04.5-base-arm64.tar.gz` |
| URL | `https://cdimage.ubuntu.com/ubuntu-base/releases/24.04.5/release/ubuntu-base-24.04.5-base-arm64.tar.gz` |
| Size | 29,936,675 bytes (28.5 MiB), shown in the UI before any fetch |
| SHA-256 | `a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2` |
| Sums | `https://cdimage.ubuntu.com/ubuntu-base/releases/24.04.5/release/SHA256SUMS` |

The SHA-256 was read live from Canonical's `SHA256SUMS` in the same
release directory at pin time; the exact byte size was cross-checked
against mirror listings of the same file (28.5 MiB). The hash pinned
in `UbuntuPackPin.MANIFEST` is the trust anchor at runtime: the
server, a mirror, or a resumed partial can never substitute bytes,
because nothing is extracted unless the finished file hashes to the
pin. Re-pinning = one manifest + this table, in one PR.

Ubuntu Base is the slim rootfs (no kernel, no desktop): ~30 MiB
download instead of a full image, and the guest is pure arm64,
matching the pinned PRoot build.

## Components

- `UbuntuPack.kt` — manifest/pin, layout, resumable downloader,
  zero-dependency tar.gz extractor, atomic install/rollback, status.
- `ProotArgv.kt` — PRoot argv + env as a pure function. One builder
  for bootstrap and (later) daemon, so both launch the guest with
  identical binds/env. Unit-tested, no Android imports, no I/O.
- `Bootstrap.kt` — idempotent bootstrap script generation (pure)
  plus a runner that executes it as its own short-lived PRoot child.
- UI: "UBUNTU PACK · SLICE 3" card — pinned size + short hash before
  fetch, download/install, bootstrap, rollback, refresh. In-flight
  work is owned outside the composition (same pattern as the W^X
  probe), so Activity recreation cannot double-start an operation.
- Manifest: `INTERNET` permission added for the pack download.

## Download contract

- Resumable: an interrupted fetch leaves `pack/<file>.part`; the
  next attempt sends `Range: bytes=<part-length>-`. A `206` must
  carry a `Content-Range` starting exactly at the resume offset
  (and the pinned total, when present) or the attempt fails with
  the `.part` kept. A `200` (Range ignored) restarts the part file
  instead of appending a second copy. `416` at exactly the pinned
  size falls through to hash verification; anywhere else the part
  is discarded as unresumable.
- Bounded: a stream longer than the pinned size aborts and deletes
  the part. An incomplete stream keeps the part for resume. A
  full-size file with the wrong SHA-256 is deleted and fetched
  fresh once; a second mismatch is terminal.
- Disk preflight before fetch: usable space must cover the
  remaining download plus 256 MiB extraction/rollback headroom.
- Corrupt-pack safety: on any failure the prior rootfs and any
  previously verified archive are untouched. The verified archive
  replaces a stale one only after its hash checks out.

## Install / swap / rollback contract

Layout under `filesDir`: `pack/` (archive + part), `rootfs/`
(current), `rootfs.prev/` (rollback slot), `rootfs.staging/`
(extraction target), and `home/`, `workspaces/`, `guest-state/`
(incl. `guest-state/tmp`, `guest-state/cache`) **outside** the rootfs.
The supervisor's own `state/` (SupervisorStore snapshot + log) is
host-only and is never bind-mounted into the guest; guest `/state`
is the dedicated `guest-state/` dir,
bind-mounted into the guest. A rootfs wipe/swap/rollback cannot
take user state with it.

Install extracts to staging, validates (`etc/os-release`, `bin/sh`),
writes a `.tanto-pack` marker (pack id, hash, extraction stats),
then renames `rootfs -> rootfs.prev` and `rootfs.staging -> rootfs`
(same filesystem). Failure before the swap leaves the running
rootfs alone; failure of the second rename renames the previous
rootfs back. Rollback swaps `rootfs` and `rootfs.prev`, so rolling
back twice returns to the newer rootfs.

Extractor safety: entry paths must normalize inside the destination
(no absolute paths, no `..` escapes) or extraction aborts; a
symlinked parent cannot redirect a write outside (canonical-parent
check); hardlinks materialize as copies from inside the rootfs;
device/fifo entries are skipped (PRoot binds host `/dev`);
entry-count and extracted-byte caps bound a hostile archive.
Ownership is not applied (single-uid app storage; PRoot fake-root
presents uid 0). Modes are best-effort, directory modes last.

## PRoot argv

`libproot.so -0 -r <rootfs> -b /dev -b /proc -b /sys
-b <home>:/root -b <workspaces>:/workspaces -b <guest-state>:/state
-b <guest-state/tmp>:/tmp -b <guest-state/cache>:/root/.cache -w /root -- <cmd>`

Env: `HOME=/root`, `USER`/`LOGNAME=root`, guest `PATH`,
`TERM=xterm-256color`, `LANG=C.UTF-8`, `TMPDIR=/tmp`,
`PROOT_TMP_DIR=<guest-state/tmp>` (host scratch, created before launch,
outside the swappable rootfs), and `PROOT_LOADER` naming the
shipped loader whenever the pin provides one (embedded-loader
extraction is W^X-blocked). Guest command must be an absolute guest
path; all host paths must be absolute.

Wired in Slice 4 (`docs/SLICE4_DAEMON.md`): the supervisor's
supervised child now launches through this argv into the installed
rootfs and refuses fail-closed when the rootfs or bootstrap marker
is missing. Slice 3 proved pack + argv + bootstrap without
conflating daemon survival into its gate.

## Bootstrap child

Separate from the daemon by design (Operit2 lesson: one child doing
both got SIGTERMed mid-apt, orphaning dpkg). The generated script
is idempotent and installs nothing:

1. Creates every dir the daemon assumes (`/root/.cache`,
   `/workspaces`, `/state`, `/tmp`, dpkg/apt dirs, `/run/lock`).
2. Fills an empty `/etc/hosts`; never overwrites a configured
   one. DNS is deliberately NOT configured: bootstrap needs no
   network, and a hardcoded public resolver would silently
   override owner network policy. Resolver choice is an explicit
   owner-approved policy in a later slice.
3. dpkg self-repair preamble: `dpkg --configure -a`, `apt-get check`.
4. Writes `/state/bootstrap-v2.done` (pack id + version) via rename,
   last — its presence means every step completed in that run.

The runner refuses to start without an installed rootfs or the
pinned PRoot+loader, stages the script atomically into `home/`
(bind-mounted `/root`), drains output with a bounded tail, and
on timeout (default 600 s) SIGKILLs the PRoot parent — PRoot
ignores SIGTERM — so the guest tree dies via `PTRACE_O_EXITKILL`
(`--kill-on-exit` in the argv covers leader exit with lingering
children), and reports `killConfirmed` only when parent death was
observed. Re-running after a kill at any point is safe.

## Gates

JVM (CI `testDebugUnitTest`, `UbuntuPackTest`): pin shape and
size-before-fetch label, Range/Content-Range parsing, disk
preflight, resume-on-206, restart-on-200, incomplete-keeps-part,
hash-mismatch-deletes-part-and-keeps-rootfs, oversize-part discard,
extraction traversal + symlinked-parent rejection, atomic swap +
reversible rollback with state surviving, unverified-archive
refusal, PRoot argv binds/env/validation, bootstrap idempotence
(marker last, no install, no daemon exec) and marker parsing.

On-device (manual; evidence = pack card status line + log):

1. Fresh install: card shows 28.5 MiB before fetch; download +
   install completes; status `pack=INSTALLED ... previous=false`.
2. Kill the app mid-download on a slow link; relaunch; download
   resumes from the part size instead of restarting (progress
   starts above zero), ends at the pinned hash, installs.
3. Run bootstrap: exit 0, `tanto-bootstrap-ok`, elapsed time and
   rootfs disk recorded (cold bootstrap measurement). Run it again:
   still exit 0 (idempotent), marker unchanged in meaning.
4. Install again over the installed rootfs: `previous=true`;
   rollback returns the prior rootfs; rollback again returns the
   newer one; files placed in `/state` and `/workspaces` survive
   every swap.
5. Rootfs wipe (delete `rootfs/` + `rootfs.prev/`, keep `state/` +
   `guest-state/`): re-install + re-bootstrap succeeds, state intact.
6. Phantom-killer: bootstrap runs as a single session tree (one
   PRoot child, no orphaned grandchildren after exit/timeout).

Not verified by this PR: any on-device gate above, CI result, and
Codex review of the head. Merge stays the owner's per-PR word.
