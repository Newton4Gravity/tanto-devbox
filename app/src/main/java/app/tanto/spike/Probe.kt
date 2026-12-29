package app.tanto.spike

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Slice 0 throwaway probe: W^X exec paths + battery snapshot.
// Gates pre-registered in docs/SLICE0_PROBE.md. No unverified PRoot
// binary is bundled; missing libproot.so reports FAIL, never pass.
object Probe {
    fun batteryLine(ctx: Context): String {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        return "battery: $pct% level=$level scale=$scale at=${System.currentTimeMillis()}"
    }

    fun deviceLine(): String =
        "device: ${Build.MANUFACTURER} ${Build.MODEL} android=${Build.VERSION.RELEASE} " +
            "sdk=${Build.VERSION.SDK_INT} fingerprint=${Build.FINGERPRINT}"

    private fun run(
        label: String,
        cmd: List<String>,
        env: Map<String, String> = emptyMap(),
    ): String = try {
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment().putAll(env)
        val p = pb.start()
        // Drain concurrently: readText() before waitFor blocks past the
        // timeout if the child hangs without closing stdout.
        val buf = StringBuilder()
        val drain = thread(isDaemon = true) {
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(buf) { if (buf.length < 500) buf.append(line).append('\n') }
                }
            } catch (_: Exception) { /* stream closed on destroy */ }
        }
        val done = p.waitFor(10, TimeUnit.SECONDS)
        if (!done) p.destroyForcibly()
        drain.join(2000)
        val out = synchronized(buf) { buf.toString() }.trim().take(500)
        if (!done) "$label: TIMEOUT out=$out"
        else "$label: exit=${p.exitValue()} out=$out"
    } catch (e: Exception) {
        "$label: EXCEPTION ${e.javaClass.simpleName}: ${e.message}"
    }

    fun runWx(ctx: Context): String {
        val lines = mutableListOf(deviceLine(), batteryLine(ctx))
        // Gate 1: direct exec from writable app-private storage.
        val script = File(ctx.filesDir, "probe-exec.sh")
        script.writeText("#!/system/bin/sh\necho wx-private-ok\n")
        script.setExecutable(true)
        lines += run("wx-filesdir-script", listOf(script.absolutePath))
        // Gate 1b: copied system binary in filesDir.
        try {
            val bin = File(ctx.filesDir, "probe-true")
            File("/system/bin/true").inputStream().use { input ->
                bin.outputStream().use { input.copyTo(it) }
            }
            bin.setExecutable(true)
            lines += run("wx-filesdir-binary", listOf(bin.absolutePath))
        } catch (e: Exception) {
            lines += "wx-filesdir-binary: EXCEPTION ${e.javaClass.simpleName}: ${e.message}"
        }
        // Gate 3: system child + SELinux context.
        lines += run("system-sh", listOf("/system/bin/sh", "-c", "id; id -Z; uname -a"))
        // Gate 2: pinned PRoot from nativeLibraryDir (W^X-safe slot).
        // Built in CI from pinned source (docs/PINNED_PROOT.md); the ELF
        // loader must ship beside it and be named via PROOT_LOADER, since
        // PRoot's embedded-loader extraction lands in writable storage
        // where W^X forbids exec.
        val nativeDir = ctx.applicationInfo.nativeLibraryDir
        val proot = File(nativeDir, "libproot.so")
        val loader = File(nativeDir, "libproot-loader.so")
        if (!proot.exists() || !loader.exists()) {
            lines += "proot: MISSING proot=${proot.exists()} loader=${loader.exists()} " +
                "at $nativeDir (gate FAIL until pinned binary bundled)"
        } else {
            lines += "proot: bytes=${proot.length()} loaderBytes=${loader.length()}"
            val env = mapOf("PROOT_LOADER" to loader.absolutePath)
            lines += run("proot-version", listOf(proot.absolutePath, "--version"), env)
            lines += run(
                "proot-child",
                listOf(proot.absolutePath, "-r", "/", "--", "/system/bin/id"),
                env,
            )
        }
        lines += batteryLine(ctx)
        val log = lines.joinToString("\n")
        File(ctx.filesDir, "probe-wx.log").writeText(log + "\n")
        return log
    }
}

// Pure gate verdicts, unit-tested.
object ProbeGate {
    fun phantomPass(aliveAt15: Int, aliveAt60: Int, spawned: Int): Boolean =
        spawned > 0 && aliveAt15 == spawned && aliveAt60 == spawned

    // Zero/negative baseline is inconclusive, counted as fail: with no
    // Operit drain measured, any Tanto drain would otherwise pass.
    fun batteryFail(tantoPctPerHour: Double, operitPctPerHour: Double): Boolean =
        operitPctPerHour <= 0 || tantoPctPerHour > 2.0 * operitPctPerHour
}
