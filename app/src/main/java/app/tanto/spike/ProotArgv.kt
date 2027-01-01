package app.tanto.spike

import java.io.File

// Slice 3 — PRoot argv as a pure function.
//
// The supervisor (Slice 2) and the bootstrap child (Bootstrap.kt)
// must launch the guest identically except for the guest command:
// same rootfs, same binds, same env. That identity is enforced by
// construction here — one builder, unit-tested on the JVM, no
// Android imports, no I/O. Callers create the host dirs first
// (PackLayout.ensureHostDirs) and own process lifetime.
//
// Bind map (host -> guest):
//   rootfs      -> /            (the pinned Ubuntu pack, swappable)
//   home        -> /root        (outside rootfs: survives swap)
//   workspaces  -> /workspaces  (outside rootfs)
//   guest-state -> /state       (dedicated guest state; the host-only
//                                SupervisorStore dir is never bound)
//   guest-state/tmp   -> /tmp   (created before launch, TMPDIR)
//   guest-state/cache -> /root/.cache (created before launch)
//   /dev, /proc, /sys bound from host (standard PRoot guest setup;
//   device nodes are never extracted from the tarball).
//
// PRoot is a compatibility layer, not a security boundary
// (docs/PINNED_PROOT.md): binds are about state surviving rootfs
// swaps, not about confining the guest.

data class ProotPaths(
    val proot: File,
    val loader: File?,
    val rootfs: File,
    val home: File,
    val workspaces: File,
    val guestState: File,
    val tmp: File,
    val cache: File,
) {
    companion object {
        fun fromLayout(layout: PackLayout, nativeLibDir: File): ProotPaths = ProotPaths(
            proot = File(nativeLibDir, ChildResolver.PROOT_NAME),
            loader = File(nativeLibDir, ChildResolver.PROOT_LOADER_NAME)
                .takeIf { it.isFile },
            rootfs = layout.rootfs,
            home = layout.home,
            workspaces = layout.workspaces,
            guestState = layout.guestState,
            tmp = layout.tmp,
            cache = layout.cache,
        )
    }
}

data class ProotCommand(val argv: List<String>, val env: Map<String, String>)

object ProotArgv {
    const val GUEST_HOME = "/root"
    const val GUEST_WORKSPACES = "/workspaces"
    const val GUEST_STATE = "/state"
    const val GUEST_TMP = "/tmp"
    const val GUEST_CACHE = "/root/.cache"
    const val GUEST_PATH =
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    fun build(paths: ProotPaths, guestCommand: List<String>): ProotCommand {
        require(guestCommand.isNotEmpty()) { "guest command must not be empty" }
        require(guestCommand.first().startsWith("/")) {
            "guest command must be an absolute guest path: ${guestCommand.first()}"
        }
        for ((label, dir) in listOf(
            "proot" to paths.proot, "rootfs" to paths.rootfs,
            "home" to paths.home, "workspaces" to paths.workspaces,
            "guestState" to paths.guestState, "tmp" to paths.tmp, "cache" to paths.cache,
        )) {
            require(dir.isAbsolute) { "$label path must be absolute: ${dir.path}" }
        }
        paths.loader?.let {
            require(it.isAbsolute) { "loader path must be absolute: ${it.path}" }
        }

        val argv = mutableListOf(
            paths.proot.absolutePath,
            // Fake root: apt/dpkg in the guest expect uid 0; the host
            // process stays the single app uid.
            "-0",
            // Single-tree lifetime: when the guest leader exits,
            // PRoot SIGKILLs every remaining tracee instead of
            // leaving orphans (e.g. dpkg) holding locks. Timeout
            // kill of the PRoot parent itself relies on
            // PTRACE_O_EXITKILL; see BootstrapRunner.
            "--kill-on-exit",
            "-r", paths.rootfs.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${paths.home.absolutePath}:$GUEST_HOME",
            "-b", "${paths.workspaces.absolutePath}:$GUEST_WORKSPACES",
            "-b", "${paths.guestState.absolutePath}:$GUEST_STATE",
            "-b", "${paths.tmp.absolutePath}:$GUEST_TMP",
            "-b", "${paths.cache.absolutePath}:$GUEST_CACHE",
            "-w", GUEST_HOME,
            // No "--" separator: guest command follows PRoot options directly.
        )
        argv += guestCommand

        val env = mutableMapOf(
            "HOME" to GUEST_HOME,
            "USER" to "root",
            "LOGNAME" to "root",
            "PATH" to GUEST_PATH,
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            "TMPDIR" to GUEST_TMP,
            // Host-side PRoot scratch: must exist before launch and
            // must not be inside the swappable rootfs.
            "PROOT_TMP_DIR" to paths.tmp.absolutePath,
        )
        // Embedded-loader extraction lands in writable storage where
        // W^X forbids exec; always name the shipped loader when the
        // pin provides one (docs/PINNED_PROOT.md).
        paths.loader?.let { env["PROOT_LOADER"] = it.absolutePath }

        return ProotCommand(argv = argv, env = env)
    }
}
