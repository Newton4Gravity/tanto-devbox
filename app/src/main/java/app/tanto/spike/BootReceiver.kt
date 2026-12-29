package app.tanto.spike

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

// Desired-running recovery: reboot, user unlock, and install-over all
// re-enter supervision iff persisted intent says running. The receiver
// decides nothing else; SupervisorService re-reads state itself, so a
// duplicate delivery (BOOT_COMPLETED + USER_UNLOCKED) is a no-op there.
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val source = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> "boot"
            Intent.ACTION_USER_UNLOCKED -> "user-unlocked"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "package-replaced"
            else -> return // whitelist: protected actions only
        }
        // Credential-encrypted storage may be unavailable pre-unlock;
        // a receiver crash helps no one, desired state retries on the
        // next unlock/boot delivery.
        try {
            handle(context, source)
        } catch (_: Exception) {
            // Nothing durable to log to if storage itself is the failure.
        }
    }

    private fun handle(context: Context, source: String) {
        val store = SupervisorStore.inFilesDir(context.filesDir)
        val snapshot = store.load()
        // Log before attempting the FGS start: if the start is refused
        // (background FGS restrictions), the durable log still shows
        // the attempt and the desired state it was based on.
        store.log(
            "boot",
            "received $source desired=${snapshot.desiredRunning} state=${snapshot.state}",
        )
        if (!snapshot.desiredRunning) return
        try {
            SupervisorService.resume(context, source)
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException. Desired
            // state stays persisted; next unlock / explicit start /
            // sticky path retries. Never crash the receiver.
            store.log(
                "boot",
                "resume refused source=$source ${e.javaClass.simpleName}: ${e.message}",
            )
        }
    }
}
