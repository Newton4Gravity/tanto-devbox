package app.tanto.spike

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import kotlin.concurrent.thread

// Slice 0 throwaway UI: W^X + phantom probe. Gates in docs/SLICE0_PROBE.md.
// UI design pass: DESIGN.md tokens only (signal green = live status,
// filled accent #22C55E, cards 12dp, buttons 8dp, status = color + text).
// Probe logic and gates unchanged; the summary below is a read-only
// parse of the log text the probe already produces.

private val Bg = Color(0xFF0A0C0A)
private val CardSurface = Color(0xFF121612)
private val SurfaceMuted = Color(0xFF1A201A)
private val Hairline = Color(0xFF263026)
private val Ink = Color(0xFFE8F0E8)
private val Muted = Color(0xFF9DB09D)
private val Signal = Color(0xFF3DFF7A)
private val FilledAccent = Color(0xFF22C55E)
private val Flame = Color(0xFFFF3B30)
private val Amber = Color(0xFFFFB020)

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
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = FilledAccent,
                    onPrimary = Color.Black,
                    background = Bg,
                    onBackground = Ink,
                    surface = CardSurface,
                    onSurface = Ink,
                    surfaceVariant = SurfaceMuted,
                    onSurfaceVariant = Muted,
                    outline = Hairline,
                    error = Flame,
                )
            ) { SpikeScreen() }
        }
    }
}

private enum class CheckState { PASS, FAIL, PENDING }

private data class CheckRow(val label: String, val state: CheckState)

// Display-only parse of Probe.runWx output. A check passes only on an
// explicit "exit=0"; TIMEOUT / EXCEPTION / MISSING / non-zero exit all
// read FAIL, and a check that has not run yet reads PENDING. This
// never feeds back into probe behavior or the pre-registered gates.
private fun parseChecks(log: String): List<CheckRow> {
    fun line(label: String): String? =
        log.lineSequence().firstOrNull { it.startsWith("$label:") }

    fun stateOf(label: String): CheckState {
        val l = line(label) ?: return CheckState.PENDING
        return if (l.contains("exit=0 out=")) CheckState.PASS else CheckState.FAIL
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
        CheckRow("filesDir script exec", stateOf("wx-filesdir-script")),
        CheckRow("filesDir binary exec", stateOf("wx-filesdir-binary")),
        CheckRow("system sh child", stateOf("system-sh")),
        CheckRow("PRoot (nativeLibraryDir)", proot),
    )
}

// Last "alive=a/b" from the heartbeat log, shown as information only:
// the phantom gate itself is judged at 15/60 min in SLICE0_PROBE.md,
// so this row is deliberately excluded from the pass/fail counts.
private fun heartbeatAlive(log: String): String? =
    Regex("""alive=(\d+)/(\d+)""").findAll(log).lastOrNull()?.value

@Composable
fun SpikeScreen() {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var log by remember { mutableStateOf("status: probe ready\npackage: app.tanto.spike") }
    var running by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }

    val checks = parseChecks(log)
    val passCount = checks.count { it.state == CheckState.PASS }
    val failCount = checks.count { it.state == CheckState.FAIL }
    val alive = heartbeatAlive(log)

    val (statusText, statusColor) = when {
        running -> "RUNNING" to Amber
        failCount > 0 -> "FAIL" to Flame
        passCount == checks.size -> "PASS" to Signal
        passCount > 0 -> "PARTIAL" to Amber
        else -> "READY" to Signal
    }

    Column(
        Modifier.fillMaxSize().background(Bg).padding(horizontal = 20.dp, vertical = 24.dp),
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
                    color = Ink,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                )
                Text(
                    "Slice 0 probe · W^X + phantom",
                    color = Muted,
                    fontSize = 14.sp,
                )
            }
            StatusPill(statusText, statusColor)
        }

        // Pass/fail summary header card.
        ProbeCard {
            SectionLabel("GATE SUMMARY")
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
                        passCount == checks.size -> "PASS — ${checks.size}/${checks.size} checks passed"
                        passCount > 0 -> "PARTIAL — $passCount/${checks.size} checks passed"
                        else -> "No result yet — run the W^X probe"
                    },
                    color = Ink,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(12.dp))
            checks.forEach { check ->
                CheckLine(check.label, check.state)
            }
            if (alive != null) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(10.dp).clip(CircleShape).background(Amber)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "phantom heartbeat",
                        color = Ink,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        alive,
                        color = Muted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        // Controls: even, full-width, >=48dp targets.
        ProbeCard {
            SectionLabel("CONTROLS")
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        running = true
                        copied = false
                        log = "running W^X probe..."
                        thread {
                            val r = Probe.runWx(ctx)
                            log = r
                            running = false
                        }
                    },
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FilledAccent,
                        contentColor = Color.Black,
                        disabledContainerColor = SurfaceMuted,
                        disabledContentColor = Muted,
                    ),
                ) {
                    Text(
                        if (running) "Running W^X probe…" else "Run W^X probe",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                ControlButton("Start phantom (20)", Ink) {
                    ctx.startForegroundService(
                        Intent(ctx, ProbeService::class.java)
                            .putExtra(ProbeService.EXTRA_COUNT, 20)
                    )
                    copied = false
                    log = "phantom started: 20 children, heartbeat in probe-heartbeat.log"
                }
                ControlButton("Stop phantom", Flame) {
                    ctx.startService(
                        Intent(ctx, ProbeService::class.java)
                            .setAction(ProbeService.ACTION_STOP)
                    )
                    copied = false
                    log = "phantom stop sent"
                }
                ControlButton("Show heartbeat log", Ink) {
                    val f = File(ctx.filesDir, "probe-heartbeat.log")
                    copied = false
                    log = if (f.exists()) f.readText().takeLast(3000)
                    else "no heartbeat log yet"
                }
            }
        }

        // Log card: fills the remaining height, scrolls internally,
        // selectable, copyable. New output scrolls into view.
        val logScroll = rememberScrollState()
        LaunchedEffect(log) { logScroll.animateScrollTo(logScroll.maxValue) }
        Surface(
            modifier = Modifier.fillMaxWidth().weight(1f),
            shape = RoundedCornerShape(12.dp),
            color = CardSurface,
            border = BorderStroke(1.dp, Hairline),
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionLabel("LOG")
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(log))
                            copied = true
                        },
                        modifier = Modifier.height(48.dp),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, Hairline),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = if (copied) Signal else Ink,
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
                    Modifier.fillMaxSize().verticalScroll(logScroll)
                ) {
                    Text(
                        log,
                        color = Muted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        Text(
            "app.tanto.spike · gates: docs/SLICE0_PROBE.md",
            color = Muted,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun ProbeCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = CardSurface,
        border = BorderStroke(1.dp, Hairline),
    ) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        color = Muted,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 2.sp,
        fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = SurfaceMuted,
        border = BorderStroke(1.dp, Hairline),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(8.dp))
            Text(
                text,
                color = Ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun CheckLine(label: String, state: CheckState) {
    val (dot, word, wordColor) = when (state) {
        CheckState.PASS -> Triple(Signal, "PASS", Signal)
        CheckState.FAIL -> Triple(Flame, "FAIL", Flame)
        CheckState.PENDING -> Triple(Hairline, "—", Muted)
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(10.dp))
        Text(label, color = Ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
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
private fun ControlButton(label: String, contentColor: Color, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, Hairline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = SurfaceMuted,
            contentColor = contentColor,
        ),
    ) {
        Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}
