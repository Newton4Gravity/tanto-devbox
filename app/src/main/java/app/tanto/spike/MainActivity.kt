package app.tanto.spike

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// Slice 0 throwaway UI: W^X + phantom probe. Gates in docs/SLICE0_PROBE.md.
// UI design pass: DESIGN.md tokens only (signal green = live status,
// filled accent #22C55E, cards 12dp, buttons 8dp, status = color + text).
// Probe logic and gates unchanged; the summary below is a read-only
// parse of the log text the probe already produces.

// DESIGN.md tokens: dark-first, light supported. The light palette keeps
// the same roles (signal green = live status only, flame = destructive/
// fail, amber = waiting) with darker status hues so status text keeps
// >= 4.5:1 contrast on light surfaces; the dark hues would not.
private data class Palette(
    val bg: Color,
    val card: Color,
    val surfaceMuted: Color,
    val hairline: Color,
    val ink: Color,
    val muted: Color,
    val signal: Color,
    val filledAccent: Color,
    val flame: Color,
    val amber: Color,
)

private val DarkPalette = Palette(
    bg = Color(0xFF0A0C0A),
    card = Color(0xFF121612),
    surfaceMuted = Color(0xFF1A201A),
    hairline = Color(0xFF263026),
    ink = Color(0xFFE8F0E8),
    muted = Color(0xFF9DB09D),
    signal = Color(0xFF3DFF7A),
    filledAccent = Color(0xFF22C55E),
    flame = Color(0xFFFF3B30),
    amber = Color(0xFFFFB020),
)

private val LightPalette = Palette(
    bg = Color(0xFFF2F5F2),
    card = Color(0xFFFFFFFF),
    surfaceMuted = Color(0xFFE4EBE4),
    hairline = Color(0xFFB7C6B7),
    ink = Color(0xFF122012),
    muted = Color(0xFF3D573D),
    signal = Color(0xFF0B7A2E),
    filledAccent = Color(0xFF22C55E),
    flame = Color(0xFFB42318),
    amber = Color(0xFF8A5A00),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Request before any probe/FGS start: on fresh Android 13+
        // installs the foreground-service notification is hidden
        // until POST_NOTIFICATIONS is granted.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent {
            val dark = isSystemInDarkTheme()
            val palette = if (dark) DarkPalette else LightPalette
            MaterialTheme(
                colorScheme = if (dark) {
                    darkColorScheme(
                        primary = palette.filledAccent,
                        onPrimary = Color.Black,
                        background = palette.bg,
                        onBackground = palette.ink,
                        surface = palette.card,
                        onSurface = palette.ink,
                        surfaceVariant = palette.surfaceMuted,
                        onSurfaceVariant = palette.muted,
                        outline = palette.hairline,
                        error = palette.flame,
                    )
                } else {
                    lightColorScheme(
                        primary = palette.filledAccent,
                        onPrimary = Color.Black,
                        background = palette.bg,
                        onBackground = palette.ink,
                        surface = palette.card,
                        onSurface = palette.ink,
                        surfaceVariant = palette.surfaceMuted,
                        onSurfaceVariant = palette.muted,
                        outline = palette.hairline,
                        error = palette.flame,
                    )
                }
            ) { SpikeScreen(palette) }
        }
    }
}

// BLOCKED is Gate 1's expected outcome (docs/SLICE0_PROBE.md): direct
// exec from filesDir is blocked on targetSdk 35, and that denial is a
// PASS for the design only together with the PRoot gate passing, which
// the overall verdict enforces by counting every row. UNEXPECTED is
// filesDir exec succeeding: recorded, never relied on, and not a pass.
private enum class CheckState { PASS, BLOCKED, UNEXPECTED, FAIL, PENDING }

private data class CheckRow(val label: String, val state: CheckState)

// Display-only parse of Probe.runWx output. System/PRoot checks pass
// only on an explicit "exit=0"; TIMEOUT / EXCEPTION / MISSING /
// non-zero exit read FAIL there. The filesDir checks are inverted:
// an exec denial (permission error, or the shell's 126 for a file it
// cannot execute) reads BLOCKED, exit=0 reads UNEXPECTED, and any
// other outcome (timeout, unrelated exception) still reads FAIL, so
// only a genuine denial counts toward the gate. A check that has not
// run yet reads PENDING. This never feeds back into probe behavior
// or the pre-registered gates.
private fun parseChecks(log: String): List<CheckRow> {
    fun line(label: String): String? =
        log.lineSequence().firstOrNull { it.startsWith("$label:") }

    fun stateOf(label: String): CheckState {
        val l = line(label) ?: return CheckState.PENDING
        return if (l.contains("exit=0 out=")) CheckState.PASS else CheckState.FAIL
    }

    fun filesDirStateOf(label: String): CheckState {
        val l = line(label) ?: return CheckState.PENDING
        val denied = l.contains("Permission denied", ignoreCase = true) ||
            l.contains("error=13") ||
            l.contains("Operation not permitted", ignoreCase = true) ||
            l.contains("exit=126 out=")
        return when {
            l.contains("exit=0 out=") -> CheckState.UNEXPECTED
            denied -> CheckState.BLOCKED
            else -> CheckState.FAIL
        }
    }

    val proot = when {
        line("proot") != null -> CheckState.FAIL // "proot: MISSING ..."
        stateOf("proot-version") == CheckState.FAIL ||
            stateOf("proot-child") == CheckState.FAIL -> CheckState.FAIL
        stateOf("proot-version") == CheckState.PASS &&
            stateOf("proot-child") == CheckState.PASS -> CheckState.PASS
        else -> CheckState.PENDING
    }
    return listOf(
        CheckRow("filesDir script exec (expected blocked)", filesDirStateOf("wx-filesdir-script")),
        CheckRow("filesDir binary exec (expected blocked)", filesDirStateOf("wx-filesdir-binary")),
        CheckRow("system sh child", stateOf("system-sh")),
        CheckRow("PRoot (nativeLibraryDir)", proot),
    )
}

// Last "alive=a/b" from the heartbeat log, shown as information only:
// the phantom gate itself is judged at 15/60 min in SLICE0_PROBE.md,
// so this row is deliberately excluded from the pass/fail counts.
private fun heartbeatAlive(log: String): String? =
    Regex("""alive=(\d+)/(\d+)""").findAll(log).lastOrNull()?.value

// Owner of the in-flight W^X probe, held outside the composition so
// Activity recreation (rotation, split-screen resize, theme change)
// cannot re-enable Run while the background thread is still writing
// probe-wx.log. The CAS is the serialization guard; the snapshot
// state is what a recreated screen re-reads, including the result
// when the thread finishes after recreation. Process death kills
// the thread with it, so this can never wedge Run across a restart.
private object WxProbeRun {
    private val inFlight = AtomicBoolean(false)
    var running by mutableStateOf(false)
        private set
    var log by mutableStateOf("status: probe ready\npackage: app.tanto.spike")

    fun start(ctx: Context) {
        if (!inFlight.compareAndSet(false, true)) return
        running = true
        log = "running W^X probe..."
        val appCtx = ctx.applicationContext
        thread {
            try {
                log = Probe.runWx(appCtx)
            } catch (e: Exception) {
                log = "probe failed: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                running = false
                inFlight.set(false)
            }
        }
    }
}

// Owner of in-flight Slice 3 pack work, held outside the composition
// for the same reason as WxProbeRun: Activity recreation must not
// re-enable Download while a fetch/install/bootstrap is running, and
// a recreated screen re-reads the last result. One operation at a
// time; the CAS is the serialization guard.
private object PackRun {
    private val inFlight = AtomicBoolean(false)
    var running by mutableStateOf(false)
        private set
    var message by mutableStateOf("pack: not checked yet")

    fun statusLine(ctx: Context): String = try {
        val layout = PackLayout(ctx.filesDir)
        val status = UbuntuPackInstaller(layout).status()
        val bootstrap = BootstrapRunner(
            layout, File(ctx.applicationInfo.nativeLibraryDir),
        ).isDone()
        "${status.statusLine()} bootstrapDone=$bootstrap"
    } catch (e: Exception) {
        "pack status failed: ${e.javaClass.simpleName}: ${e.message}"
    }

    fun refresh(ctx: Context) {
        if (!running) message = statusLine(ctx)
    }

    fun run(ctx: Context, label: String, op: (PackLayout) -> String) {
        if (!inFlight.compareAndSet(false, true)) return
        running = true
        message = "$label running..."
        val appCtx = ctx.applicationContext
        thread {
            try {
                val layout = PackLayout(appCtx.filesDir)
                val result = op(layout)
                message = "$label ok: $result\n${statusLine(appCtx)}"
                WxProbeRun.log = message
            } catch (e: Exception) {
                message = "$label failed: ${e.javaClass.simpleName}: ${e.message}" +
                    "\n${statusLine(appCtx)}"
                WxProbeRun.log = message
            } finally {
                running = false
                inFlight.set(false)
            }
        }
    }
}

@Composable
private fun SpikeScreen(palette: Palette) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // Read from the recreation-proof owner, not remember: a recreated
    // screen sees the probe still running (Run stays disabled) and
    // receives its result when the thread lands.
    val log = WxProbeRun.log
    val running = WxProbeRun.running
    var copied by remember { mutableStateOf(false) }

    val checks = parseChecks(log)
    // Expected filesDir denial counts toward the gate; the overall
    // PASS still requires every row, PRoot included, per Gate 1+2.
    val passCount = checks.count {
        it.state == CheckState.PASS || it.state == CheckState.BLOCKED
    }
    val failCount = checks.count { it.state == CheckState.FAIL }
    val unexpectedCount = checks.count { it.state == CheckState.UNEXPECTED }
    val alive = heartbeatAlive(log)

    // Slice 2 supervisor status: read-only view of the persisted
    // snapshot; the service owns every transition.
    var supervisorStatus by remember {
        mutableStateOf(
            SupervisorStore.inFilesDir(ctx.filesDir).load().statusLine()
        )
    }
    fun refreshSupervisor() {
        supervisorStatus =
            SupervisorStore.inFilesDir(ctx.filesDir).load().statusLine()
    }
    // Slice 3 pack status on first composition (read-only check).
    LaunchedEffect(Unit) { PackRun.refresh(ctx) }

    val (statusText, statusColor) = when {
        running -> "RUNNING" to palette.amber
        failCount > 0 -> "FAIL" to palette.flame
        unexpectedCount > 0 -> "PARTIAL" to palette.amber
        passCount == checks.size -> "PASS" to palette.signal
        passCount > 0 -> "PARTIAL" to palette.amber
        else -> "READY" to palette.signal
    }

    // Outer column scrolls so short-height / landscape / split-screen
    // viewports can still reach every control; the log card below
    // therefore takes a bounded height instead of weight(1f), which
    // a scrollable column cannot measure.
    Column(
        Modifier.fillMaxSize().background(palette.bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header: name, what this screen is, live status pill.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    "TANTO SPIKE",
                    color = palette.ink,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                )
                Text(
                    "Slice 0 probe · W^X + phantom",
                    color = palette.muted,
                    fontSize = 14.sp,
                )
            }
            StatusPill(statusText, statusColor, palette)
        }

        // Pass/fail summary header card.
        ProbeCard(palette) {
            SectionLabel("GATE SUMMARY", palette)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(12.dp).clip(CircleShape).background(statusColor)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    when {
                        running -> "Probe running…"
                        failCount > 0 -> "FAIL — $passCount/${checks.size} checks passed"
                        unexpectedCount > 0 ->
                            "PARTIAL — filesDir exec worked, not relied on"
                        passCount == checks.size -> "PASS — ${checks.size}/${checks.size} checks passed"
                        passCount > 0 -> "PARTIAL — $passCount/${checks.size} checks passed"
                        else -> "No result yet — run the W^X probe"
                    },
                    color = palette.ink,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(12.dp))
            checks.forEach { check ->
                CheckLine(check.label, check.state, palette)
            }
            if (alive != null) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(10.dp).clip(CircleShape).background(palette.amber)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "phantom heartbeat",
                        color = palette.ink,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        alive,
                        color = palette.muted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        // Slice 4 daemon supervisor: desired state survives
        // kill/reboot; start/stop here are the only places desired
        // state changes. Start refuses FAILED by name until the
        // Ubuntu pack is installed and bootstrapped.
        ProbeCard(palette) {
            SectionLabel("DAEMON SUPERVISOR · SLICE 4", palette)
            Spacer(Modifier.height(8.dp))
            Text(
                supervisorStatus,
                color = palette.ink,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ControlButton("Start supervisor", palette.ink, palette) {
                    SupervisorService.start(ctx)
                    copied = false
                    WxProbeRun.log =
                        "supervisor start sent (desired=running persisted)"
                    refreshSupervisor()
                }
                ControlButton("Stop supervisor", palette.flame, palette) {
                    SupervisorService.stop(ctx)
                    copied = false
                    WxProbeRun.log =
                        "supervisor stop sent (desired=stopped persisted)"
                    refreshSupervisor()
                }
                ControlButton("Refresh supervisor status", palette.ink, palette) {
                    refreshSupervisor()
                }
                ControlButton("Show supervisor log", palette.ink, palette) {
                    val tail = SupervisorStore.inFilesDir(ctx.filesDir).logTail()
                    copied = false
                    WxProbeRun.log = tail.ifEmpty { "no supervisor log yet" }
                    refreshSupervisor()
                }
                val pm = ctx.getSystemService(PowerManager::class.java)
                if (!pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
                    ControlButton(
                        "Request battery exemption", palette.amber, palette
                    ) {
                        ctx.startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + ctx.packageName),
                            )
                        )
                    }
                }
            }
        }

        // Slice 3 Ubuntu pack: pinned size is shown before any fetch;
        // download is resumable + hash-verified, install is an atomic
        // swap with rollback, bootstrap is its own child (not daemon).
        ProbeCard(palette) {
            SectionLabel("UBUNTU PACK · SLICE 3", palette)
            Spacer(Modifier.height(8.dp))
            val pin = UbuntuPackPin.MANIFEST
            Text(
                "${pin.id}\n${pin.sizeLabel()} · sha256 ${pin.sha256.take(16)}...\n" +
                    PackRun.message,
                color = palette.ink,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ControlButton(
                    if (PackRun.running) "Pack work running..."
                    else "Download (${pin.sizeLabel()}) + install Ubuntu",
                    palette.ink, palette,
                ) {
                    copied = false
                    PackRun.run(ctx, "download+install") { layout ->
                        val installer = UbuntuPackInstaller(layout)
                        installer.download { done, total ->
                            PackRun.message =
                                "downloading $done/$total bytes (resumable)"
                        }
                        installer.install().statusLine()
                    }
                }
                ControlButton("Run bootstrap child", palette.ink, palette) {
                    copied = false
                    PackRun.run(ctx, "bootstrap") { layout ->
                        val result = BootstrapRunner(
                            layout, File(ctx.applicationInfo.nativeLibraryDir),
                        ).run()
                        "${result.statusLine()}\n${result.outputTail}"
                    }
                }
                ControlButton("Rollback rootfs", palette.amber, palette) {
                    copied = false
                    PackRun.run(ctx, "rollback") { layout ->
                        UbuntuPackInstaller(layout).rollback().statusLine()
                    }
                }
                ControlButton("Refresh pack status", palette.ink, palette) {
                    PackRun.refresh(ctx)
                }
            }
        }

        // Controls: even, full-width, >=48dp targets.
        ProbeCard(palette) {
            SectionLabel("CONTROLS", palette)
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        copied = false
                        WxProbeRun.start(ctx)
                    },
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.filledAccent,
                        contentColor = Color.Black,
                        disabledContainerColor = palette.surfaceMuted,
                        disabledContentColor = palette.muted,
                    ),
                ) {
                    Text(
                        if (running) "Running W^X probe…" else "Run W^X probe",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                ControlButton("Start phantom (20)", palette.ink, palette) {
                    ctx.startForegroundService(
                        Intent(ctx, ProbeService::class.java)
                            .putExtra(ProbeService.EXTRA_COUNT, 20)
                    )
                    copied = false
                    WxProbeRun.log = "phantom started: 20 children, heartbeat in probe-heartbeat.log"
                }
                ControlButton("Stop phantom", palette.flame, palette) {
                    ctx.startService(
                        Intent(ctx, ProbeService::class.java)
                            .setAction(ProbeService.ACTION_STOP)
                    )
                    copied = false
                    WxProbeRun.log = "phantom stop sent"
                }
                ControlButton("Show heartbeat log", palette.ink, palette) {
                    val f = File(ctx.filesDir, "probe-heartbeat.log")
                    copied = false
                    WxProbeRun.log = if (f.exists()) f.readText().takeLast(3000)
                    else "no heartbeat log yet"
                }
            }
        }

        // Log card: bounded height inside the scrolling outer column,
        // scrolls internally, selectable, copyable. New output
        // scrolls into view.
        val logScroll = rememberScrollState()
        LaunchedEffect(log) { logScroll.animateScrollTo(logScroll.maxValue) }
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 420.dp),
            shape = RoundedCornerShape(12.dp),
            color = palette.card,
            border = BorderStroke(1.dp, palette.hairline),
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionLabel("LOG", palette)
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(log))
                            copied = true
                        },
                        modifier = Modifier.height(48.dp),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, palette.hairline),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = if (copied) palette.signal else palette.ink,
                        ),
                    ) {
                        Text(
                            if (copied) "Copied" else "Copy log",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                SelectionContainer(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(logScroll)
                ) {
                    Text(
                        log,
                        color = palette.muted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        Text(
            "app.tanto.spike · gates: docs/SLICE0_PROBE.md",
            color = palette.muted,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun ProbeCard(palette: Palette, content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.card,
        border = BorderStroke(1.dp, palette.hairline),
    ) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun SectionLabel(text: String, palette: Palette) {
    Text(
        text,
        color = palette.muted,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 2.sp,
        fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun StatusPill(text: String, color: Color, palette: Palette) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = palette.surfaceMuted,
        border = BorderStroke(1.dp, palette.hairline),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(8.dp))
            Text(
                text,
                color = palette.ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun CheckLine(label: String, state: CheckState, palette: Palette) {
    val (dot, word, wordColor) = when (state) {
        CheckState.PASS -> Triple(palette.signal, "PASS", palette.signal)
        CheckState.BLOCKED -> Triple(palette.signal, "BLOCKED — PASS", palette.signal)
        CheckState.UNEXPECTED -> Triple(palette.amber, "EXEC WORKED", palette.amber)
        CheckState.FAIL -> Triple(palette.flame, "FAIL", palette.flame)
        CheckState.PENDING -> Triple(palette.hairline, "—", palette.muted)
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(10.dp))
        Text(label, color = palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text(
            word,
            color = wordColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun ControlButton(
    label: String,
    contentColor: Color,
    palette: Palette,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, palette.hairline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = palette.surfaceMuted,
            contentColor = contentColor,
        ),
    ) {
        Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}
