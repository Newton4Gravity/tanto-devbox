package app.tanto.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

// Slice 4 gates, JVM side: daemon argv points at the installed
// Ubuntu rootfs via ProotArgv (never the Slice 2 placeholder
// guest), every missing piece refuses fail-closed with a named
// reason, and the start/stop/recovery decisions the service
// executes cannot resurrect, wedge, or claim a phantom RUNNING.
// On-device gates are listed in docs/SLICE4_DAEMON.md.
class DaemonChildTest {

    private class Fixture {
        val filesDir: File = Files.createTempDirectory("tanto-daemon").toFile()
        val nativeDir: File = Files.createTempDirectory("tanto-native").toFile()
        val layout = PackLayout(filesDir)
        val packId: String = UbuntuPackPin.MANIFEST.id

        init {
            File(nativeDir, ChildResolver.PROOT_NAME).writeText("fake-proot")
            File(nativeDir, ChildResolver.PROOT_LOADER_NAME).writeText("fake-loader")
            layout.ensureHostDirs()
            installRootfs(packId)
            writeBootstrapMarker(packId)
        }

        fun installRootfs(id: String) {
            val usrBin = File(layout.rootfs, "usr/bin").apply { mkdirs() }
            File(usrBin, "sh").writeText("fake")
            File(usrBin, "sleep").writeText("fake")
            File(layout.rootfs, UbuntuPackInstaller.MARKER_NAME)
                .writeText("id=$id\nsha256=${UbuntuPackPin.MANIFEST.sha256}\n")
        }

        fun writeBootstrapMarker(id: String) {
            File(layout.guestState, BootstrapScript.MARKER_NAME)
                .writeText("pack=$id\nversion=${BootstrapScript.VERSION}\n")
        }

        fun resolve(): ChildResolution =
            ChildResolver.resolveDaemon(layout, nativeDir)

        fun refusedReason(): String = when (val r = resolve()) {
            is ChildResolution.Refused -> r.reason
            is ChildResolution.Ready ->
                throw AssertionError("expected refusal, got argv=${r.spec.argv}")
        }

        fun cleanup() {
            filesDir.deleteRecursively()
            nativeDir.deleteRecursively()
        }
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        val f = Fixture()
        try {
            block(f)
        } finally {
            f.cleanup()
        }
    }

    // ---- daemon argv ----

    @Test fun daemonArgvRunsGuestInsideInstalledRootfs() = withFixture { f ->
        val spec = when (val r = f.resolve()) {
            is ChildResolution.Ready -> r.spec
            is ChildResolution.Refused ->
                throw AssertionError("expected ready: ${r.reason}")
        }
        assertEquals(ChildKind.PROOT, spec.kind)
        assertEquals(
            File(f.nativeDir, ChildResolver.PROOT_NAME).absolutePath,
            spec.argv.first(),
        )
        // Rootfs is the installed Ubuntu pack, never host "/".
        val rootfsAt = spec.argv.indexOf("-r")
        assertTrue(rootfsAt >= 0)
        assertEquals(f.layout.rootfs.absolutePath, spec.argv[rootfsAt + 1])
        assertFalse(spec.argv.contains("/system/bin/sleep"))
        // Single-tree lifetime + state binds outside the rootfs.
        assertTrue(spec.argv.contains("--kill-on-exit"))
        assertTrue(spec.argv.contains("-0"))
        for (bind in listOf(
            "${f.layout.home.absolutePath}:/root",
            "${f.layout.workspaces.absolutePath}:/workspaces",
            "${f.layout.guestState.absolutePath}:/state",
            "${f.layout.tmp.absolutePath}:/tmp",
            "/dev", "/proc", "/sys",
        )) {
            assertTrue("missing bind $bind in ${spec.argv}", spec.argv.contains(bind))
        }
        // SupervisorStore dir (layout.state) is host-only: no bind
        // may expose it or anything under it to the guest.
        assertFalse(
            "supervisor state must not be bound: ${spec.argv}",
            spec.argv.any {
                it == f.layout.state.absolutePath ||
                    it.startsWith(f.layout.state.absolutePath + "/") ||
                    it.startsWith(f.layout.state.absolutePath + ":")
            },
        )
        // Guest leader execs sleep: one guest process, no shell
        // grandchild left behind the supervised tree.
        assertFalse(spec.argv.contains("--"))
        assertEquals(
            ChildResolver.GUEST_COMMAND,
            spec.argv.takeLast(ChildResolver.GUEST_COMMAND.size),
        )
        assertTrue(spec.argv.last().contains("exec /usr/bin/sleep"))
        // Loader + host scratch env, identical to bootstrap launch.
        assertEquals(
            File(f.nativeDir, ChildResolver.PROOT_LOADER_NAME).absolutePath,
            spec.env["PROOT_LOADER"],
        )
        assertEquals(f.layout.tmp.absolutePath, spec.env["PROOT_TMP_DIR"])
        assertEquals("/root", spec.env["HOME"])
    }

    @Test fun daemonArgvConfiguresNoPublicDns() = withFixture { f ->
        val spec = (f.resolve() as ChildResolution.Ready).spec
        val joined = (spec.argv + spec.env.entries.map { "${it.key}=${it.value}" })
            .joinToString(" ")
        // No resolver bind, no nameserver, no hardcoded public DNS:
        // /etc/resolv.conf stays as the pinned pack shipped it and
        // INTERNET stays the Slice 3 hash-scoped download permission.
        assertFalse(joined.contains("resolv.conf"))
        assertFalse(joined.contains("nameserver"))
        assertFalse(joined.contains("1.1.1.1"))
        assertFalse(joined.contains("8.8.8.8"))
        assertFalse(spec.env.keys.any { it.contains("DNS", ignoreCase = true) })
    }

    // ---- fail-closed refusals ----

    @Test fun refusesWithoutProotOrLoader() = withFixture { f ->
        File(f.nativeDir, ChildResolver.PROOT_LOADER_NAME).delete()
        assertTrue(f.refusedReason().contains("loader missing"))
        File(f.nativeDir, ChildResolver.PROOT_NAME).delete()
        assertTrue(f.refusedReason().contains("PRoot missing"))
    }

    @Test fun refusesWithoutInstalledRootfs() = withFixture { f ->
        f.layout.rootfs.deleteRecursively()
        val reason = f.refusedReason()
        assertTrue(reason.contains("rootfs not installed"))
        assertTrue(reason.contains("download+install"))
    }

    @Test fun refusesWithoutPackMarker() = withFixture { f ->
        File(f.layout.rootfs, UbuntuPackInstaller.MARKER_NAME).delete()
        assertTrue(f.refusedReason().contains("pack marker missing"))
    }

    @Test fun refusesWrongPackId() = withFixture { f ->
        f.installRootfs("ubuntu-base-99.99-arm64")
        val reason = f.refusedReason()
        assertTrue(reason.contains("!= pinned"))
        assertTrue(reason.contains(f.packId))
    }

    @Test fun refusesWithoutBootstrapMarker() = withFixture { f ->
        File(f.layout.guestState, BootstrapScript.MARKER_NAME).delete()
        val reason = f.refusedReason()
        assertTrue(reason.contains("bootstrap marker missing/stale"))
        assertTrue(reason.contains("run the bootstrap child"))
    }

    @Test fun refusesStaleBootstrapMarkerForOtherPack() = withFixture { f ->
        f.writeBootstrapMarker("ubuntu-base-99.99-arm64")
        assertTrue(f.refusedReason().contains("bootstrap marker"))
    }

    @Test fun refusesWhenGuestBinariesMissing() = withFixture { f ->
        File(f.layout.rootfs, "usr/bin/sleep").delete()
        assertTrue(f.refusedReason().contains("guest /bin/sh or /usr/bin/sleep missing"))
    }

    @Test fun refusalIsTerminalStateWithVisibleReasonAndNoLocks() {
        // The service lands a refusal in FAILED from STARTING: legal
        // transition, locks released, reason in the status line,
        // no child claimed.
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.STARTING, SupervisorState.FAILED,
            )
        )
        assertFalse(SupervisorPolicy.locksHeld(SupervisorState.FAILED))
        val snap = SupervisorSnapshot(
            desiredRunning = true,
            state = SupervisorState.FAILED,
            childKind = ChildKind.NONE,
            childPid = -1,
            detail = "daemon refused: bootstrap marker missing/stale",
        )
        assertTrue(snap.statusLine().contains("state=FAILED"))
        assertTrue(snap.statusLine().contains("pid=-1"))
        assertTrue(snap.statusLine().contains("bootstrap marker"))
    }

    // ---- recovery / start / stop decisions ----

    @Test fun recoveryClearsPhantomRunningAndChildClaim() {
        val persisted = SupervisorSnapshot(
            desiredRunning = true,
            state = SupervisorState.RUNNING,
            childKind = ChildKind.PROOT,
            childPid = 4242,
            restartCount = 3,
        )
        val recovered = SupervisorPolicy.recoveredSnapshot(persisted)
        assertEquals(SupervisorState.STARTING, recovered.state)
        assertEquals(ChildKind.NONE, recovered.childKind)
        assertEquals(-1L, recovered.childPid)
        assertTrue(recovered.desiredRunning)
        assertEquals(3, recovered.restartCount)

        val stopped = SupervisorPolicy.recoveredSnapshot(
            persisted.copy(desiredRunning = false)
        )
        assertEquals(SupervisorState.IDLE, stopped.state)
        assertEquals(-1L, stopped.childPid)
        assertFalse(stopped.desiredRunning)
    }

    @Test fun resumeNeverResurrectsAfterExplicitStop() {
        val refuse = SupervisorPolicy.StartDecision.REFUSE_NOT_DESIRED
        // RESUME/boot/sticky with desired stopped: refuse from any
        // observed state; only explicit START writes intent.
        for (state in SupervisorState.entries) {
            assertEquals(
                refuse,
                SupervisorPolicy.startDecision(
                    explicit = false, desiredRunning = false,
                    state = state, childActive = false,
                ),
            )
        }
        assertEquals(
            SupervisorPolicy.StartDecision.SPAWN,
            SupervisorPolicy.startDecision(
                explicit = true, desiredRunning = false,
                state = SupervisorState.IDLE, childActive = false,
            ),
        )
        assertEquals(
            SupervisorPolicy.StartDecision.SPAWN,
            SupervisorPolicy.startDecision(
                explicit = false, desiredRunning = true,
                state = SupervisorState.FAILED, childActive = false,
            ),
        )
    }

    @Test fun startDecisionActiveDeferredAndRecovered() {
        val active = SupervisorPolicy.StartDecision.ALREADY_ACTIVE
        assertEquals(
            active,
            SupervisorPolicy.startDecision(true, true, SupervisorState.RUNNING, true),
        )
        assertEquals(
            active,
            SupervisorPolicy.startDecision(false, true, SupervisorState.BACKOFF, false),
        )
        assertEquals(
            active,
            SupervisorPolicy.startDecision(true, true, SupervisorState.STARTING, true),
        )
        // Recovered STARTING owns no child yet: must spawn, not
        // report already-active forever.
        assertEquals(
            SupervisorPolicy.StartDecision.SPAWN,
            SupervisorPolicy.startDecision(false, true, SupervisorState.STARTING, false),
        )
        // Rapid stop -> start defers; finalization runs it.
        assertEquals(
            SupervisorPolicy.StartDecision.DEFER_UNTIL_STOP,
            SupervisorPolicy.startDecision(true, false, SupervisorState.STOPPING, true),
        )
        assertEquals(
            SupervisorPolicy.AfterStop.RESTART_DEFERRED_START,
            SupervisorPolicy.afterStopFinalized(desiredRunning = true),
        )
        assertEquals(
            SupervisorPolicy.AfterStop.SHUTDOWN,
            SupervisorPolicy.afterStopFinalized(desiredRunning = false),
        )
    }

    @Test fun stopDecisionMatrix() {
        assertEquals(
            SupervisorPolicy.StopDecision.STOP_CHILD,
            SupervisorPolicy.stopDecision(SupervisorState.RUNNING, hasLiveChild = true),
        )
        assertEquals(
            SupervisorPolicy.StopDecision.FINALIZE_NOW,
            SupervisorPolicy.stopDecision(SupervisorState.BACKOFF, hasLiveChild = false),
        )
        assertEquals(
            SupervisorPolicy.StopDecision.FINALIZE_NOW,
            SupervisorPolicy.stopDecision(SupervisorState.FAILED, hasLiveChild = false),
        )
        // Repeat stop is idempotent, never a second finalizer.
        assertEquals(
            SupervisorPolicy.StopDecision.ALREADY_STOPPING,
            SupervisorPolicy.stopDecision(SupervisorState.STOPPING, hasLiveChild = true),
        )
        assertEquals(
            SupervisorPolicy.StopDecision.ALREADY_STOPPING,
            SupervisorPolicy.stopDecision(SupervisorState.STOPPING, hasLiveChild = false),
        )
        // STOPPING can always finalize to IDLE (deadline path).
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.STOPPING, SupervisorState.IDLE,
            )
        )
    }

    @Test fun orphanIdentityMatchesOnlyThisDaemon() = withFixture { f ->
        val proot = File(f.nativeDir, ChildResolver.PROOT_NAME).absolutePath
        val rootfs = f.layout.rootfs.absolutePath
        val daemonCmdline = listOf(
            proot, "-0", "--kill-on-exit", "-r", rootfs,
            "-b", "/dev",
        ).plus(ChildResolver.GUEST_COMMAND).joinToString("\u0000")
        assertTrue(DaemonOrphan.matchesDaemon(daemonCmdline, proot, rootfs))

        // Bootstrap child: same PRoot + rootfs, different guest.
        val bootstrapCmdline = listOf(
            proot, "-0", "--kill-on-exit", "-r", rootfs,
            "-b", "/dev",
        ).plus(BootstrapScript.guestCommand()).joinToString("\u0000")
        assertFalse(DaemonOrphan.matchesDaemon(bootstrapCmdline, proot, rootfs))

        // Reused pid running something else entirely.
        assertFalse(
            DaemonOrphan.matchesDaemon(
                "/system/bin/sleep\u000086400", proot, rootfs,
            )
        )
        assertFalse(DaemonOrphan.matchesDaemon("", proot, rootfs))
    }

    @Test fun legacyPlaceholderKindStillParsesFromPersistedState() {
        // Slice 2 installs may have childKind=PLACEHOLDER_SHELL on
        // disk; loading must not crash or resurrect it as running.
        val dir = Files.createTempDirectory("tanto-legacy").toFile()
        try {
            File(dir, SupervisorStore.STATE_NAME).writeText(
                "desiredRunning=true\nstate=RUNNING\n" +
                    "childKind=PLACEHOLDER_SHELL\nchildPid=123\n"
            )
            val recovered = SupervisorPolicy.recoveredSnapshot(
                SupervisorStore(dir).load()
            )
            assertEquals(SupervisorState.STARTING, recovered.state)
            assertEquals(ChildKind.NONE, recovered.childKind)
            assertEquals(-1L, recovered.childPid)
        } finally {
            dir.deleteRecursively()
        }
    }
}
