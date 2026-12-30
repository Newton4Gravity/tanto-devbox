package app.tanto.spike

// Phase A2 residual: stop verification policy. Pure and JVM-tested;
// SupervisorService only executes the verdicts.
//
// Sending SIGTERM, and even SIGKILL, is not proof the child died:
// a process in uninterruptible sleep (or a lost exit event) can
// outlive both. The supervisor must therefore never report a clean
// shutdown -- IDLE, service shutdown, or a deferred respawn --
// while the child it owns is still alive. It re-kills and
// re-checks on a bounded schedule instead, and if the bound is
// exhausted it lands in FAILED with the kill explicitly
// unconfirmed (child pid retained for the next process's orphan
// sweep), never in a clean IDLE.
//
// Scope honesty: [childAlive] is the supervised parent process
// only (Process.isAlive). PRoot tracees/descendants are not
// observed here; --kill-on-exit and PTRACE_O_EXITKILL are the
// mechanisms expected to take them with the parent, but that is
// a device-verification claim, not something this policy proves.
object ChildTerminationPolicy {
    // First verification this long after the SIGKILL escalation
    // (SupervisorPolicy.STOP_GRACE_MS after SIGTERM).
    const val VERIFY_MARGIN_MS = 5_000L

    // Interval between re-kill/re-check rounds while unconfirmed.
    const val RECHECK_MS = 5_000L

    // Bounded: after this many unconfirmed rechecks the stop
    // fails honestly instead of wedging in STOPPING forever or
    // finalizing clean over a live child.
    const val MAX_RECHECKS = 6

    enum class StopVerdict {
        // Child confirmed dead: IDLE / shutdown / deferred start
        // are all honest now.
        FINALIZE_CLEAN,

        // Child still alive: SIGKILL again, stay STOPPING, keep
        // the pid, re-check after RECHECK_MS. No clean report,
        // no respawn (never two child trees).
        RECHECK_UNCONFIRMED,

        // Bound exhausted with the child still alive: FAILED,
        // kill unconfirmed, pid retained. Not clean, not wedged.
        FAIL_UNCONFIRMED,
    }

    // [rechecksDone] counts unconfirmed rechecks already performed
    // (0 at the first verification). A live child can never yield
    // FINALIZE_CLEAN, at any count.
    fun verdict(childAlive: Boolean, rechecksDone: Int): StopVerdict = when {
        !childAlive -> StopVerdict.FINALIZE_CLEAN
        rechecksDone < MAX_RECHECKS -> StopVerdict.RECHECK_UNCONFIRMED
        else -> StopVerdict.FAIL_UNCONFIRMED
    }

    // Worst-case stop bound: SIGTERM grace + verify margin + every
    // recheck interval. With the current constants: 40s.
    fun totalBoundMs(
        graceMs: Long = SupervisorPolicy.STOP_GRACE_MS,
    ): Long = graceMs + VERIFY_MARGIN_MS + MAX_RECHECKS * RECHECK_MS
}
