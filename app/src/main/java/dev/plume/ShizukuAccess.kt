package dev.plume

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/**
 * Shizuku (shizuku.rikka.app) runs shell commands with ADB's rights, started once from the TV itself with wireless
 * debugging, so Plume can give itself its ADB-only accesses with no computer. It is a second way next to
 * [LocalAdb], for TVs where ADB over the network is off or only pairs over TLS (Android 11 and later).
 */
internal object ShizukuAccess {
    const val PACKAGE = "moe.shizuku.privileged.api"
    private const val REQUEST = 0x5A1

    enum class State { MISSING, STOPPED, ASK, READY }

    fun state(ctx: Context): State {
        val installed = try { ctx.packageManager.getPackageInfo(PACKAGE, 0); true } catch (_: PackageManager.NameNotFoundException) { false }
        if (!installed) return State.MISSING
        val running = try { Shizuku.pingBinder() && !Shizuku.isPreV11() } catch (_: Exception) { false }
        if (!running) return State.STOPPED
        return if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) State.READY else State.ASK
    }

    /** Shows Shizuku's own Allow dialog; [done] runs once, on the main thread, with the answer. */
    fun ask(done: (Boolean) -> Unit) {
        lateinit var listener: Shizuku.OnRequestPermissionResultListener
        listener = Shizuku.OnRequestPermissionResultListener { code, result ->
            if (code != REQUEST) return@OnRequestPermissionResultListener
            Shizuku.removeRequestPermissionResultListener(listener)
            done(result == PackageManager.PERMISSION_GRANTED)
        }
        try {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQUEST)
        } catch (e: Exception) {
            Shizuku.removeRequestPermissionResultListener(listener)
            done(false)
        }
    }

    /** Runs one [command] in Shizuku's shell and waits for it: true when it exits with 0. Not on the main thread. */
    fun run(command: String): Boolean = try {
        // Shizuku 13 hides newProcess; it is still the simplest way to run one shell line.
        val newProcess = Shizuku::class.java.getDeclaredMethod("newProcess",
            Array<String>::class.java, Array<String>::class.java, String::class.java).apply { isAccessible = true }
        val process = newProcess.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
        process.waitFor() == 0
    } catch (e: Exception) {
        android.util.Log.w("Plume", "Shizuku command failed ($e)")
        false
    }
}
