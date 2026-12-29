package app.tanto.spike

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlin.concurrent.thread

// Slice 0 throwaway UI: W^X + phantom probe. Gates in docs/SLICE0_PROBE.md.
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
        setContent { SpikeScreen() }
    }
}

@Composable
fun SpikeScreen() {
    val ctx = LocalContext.current
    var log by remember { mutableStateOf("status: probe ready\npackage: app.tanto.spike") }
    Column(
        Modifier.fillMaxSize().background(Color(0xFF0A0C0A)).padding(24.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text("TANTO SPIKE", color = Color(0xFFE8F0E8), fontSize = 28.sp)
        Button(onClick = {
            log = "running W^X probe..."
            thread { val r = Probe.runWx(ctx); log = r }
        }) { Text("Run W^X probe") }
        Button(onClick = {
            ctx.startForegroundService(
                Intent(ctx, ProbeService::class.java).putExtra(ProbeService.EXTRA_COUNT, 20)
            )
            log = "phantom started: 20 children, heartbeat in probe-heartbeat.log"
        }) { Text("Start phantom (20)") }
        Button(onClick = {
            ctx.startService(
                Intent(ctx, ProbeService::class.java).setAction(ProbeService.ACTION_STOP)
            )
            log = "phantom stop sent"
        }) { Text("Stop phantom") }
        Button(onClick = {
            val f = File(ctx.filesDir, "probe-heartbeat.log")
            log = if (f.exists()) f.readText().takeLast(3000) else "no heartbeat log yet"
        }) { Text("Show heartbeat log") }
        Text(log, color = Color(0xFF9DB09D), fontSize = 14.sp)
    }
}
