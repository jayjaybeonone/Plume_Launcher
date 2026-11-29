package dev.plume

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/**
 * PiPup-compatible popups (github.com/rogro82/PiPup): Home Assistant, Tasker or a script sends
 * `POST http://<tv>:7979/notify` with a JSON body, and the popup shows as a Cue alert, on Home and over apps.
 * Off until the user turns on **Cue → Popups from your network**. It runs while Plume's process does (the
 * notification listener keeps that process alive), so it needs no service of its own.
 *
 * The JSON is PiPup's: `title`, `message`, `duration` (seconds) and `media.image.uri`. Its colours, sizes and
 * position are ignored on purpose: the popup looks like every other Cue alert.
 */
internal object PiPupServer {
    const val PORT = 7979
    private const val PREF = "isl_pipup"
    @Volatile private var socket: ServerSocket? = null

    val running get() = socket?.isClosed == false

    /** Starts or stops the server to match the setting. Safe to call often, from any thread. */
    @Synchronized fun sync(ctx: Context) {
        val on = ctx.getSharedPreferences("home", Context.MODE_PRIVATE).let { it.getBoolean("isl_on", true) && it.getBoolean(PREF, false) }
        if (on == running) return
        if (!on) {
            runCatching { socket?.close() }
            socket = null
            return
        }
        val s = try {
            ServerSocket(PORT) // PiPup's own port, so senders that already speak PiPup need no change
        } catch (e: IOException) {
            android.util.Log.w("Plume", "PiPup port $PORT is taken ($e)")
            return
        }
        socket = s
        val app = ctx.applicationContext
        Thread({ serve(app, s) }, "pipup").apply { isDaemon = true }.start()
    }

    private fun serve(ctx: Context, server: ServerSocket) {
        while (!server.isClosed) {
            val s = try { server.accept() } catch (e: IOException) { return }
            // One short request at a time is plenty for popups; a slow sender can't hold the port for long.
            try {
                s.use { handle(ctx, it) }
            } catch (e: Exception) {
                android.util.Log.w("Plume", "PiPup request failed ($e)")
            }
        }
    }

    private fun handle(ctx: Context, s: Socket) {
        s.soTimeout = 10_000
        val input = BufferedInputStream(s.getInputStream())
        val out = s.getOutputStream()
        val request = readLine(input) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input)?.takeIf { it.isNotEmpty() } ?: break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val method = request.substringBefore(' ')
        val path = request.substringAfter(' ').substringBefore(' ').substringBefore('?')
        when (pipupRoute(method, path)) {
            PiPupRoute.STATUS -> reply(out, 200, "Plume is listening for PiPup popups.")
            PiPupRoute.CANCEL -> { CueAlerts.removed(KEY); reply(out, 200, "OK") }
            PiPupRoute.NOTIFY -> {
                val length = headers["content-length"]?.toIntOrNull() ?: -1
                if (length !in 1..MAX_BODY) return reply(out, 413, "Send a JSON body up to 64 KB.")
                if (headers["content-type"].orEmpty().startsWith("multipart/")) return reply(out, 415, "Send JSON. Give a picture as media.image.uri.")
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = input.read(body, read, length - read)
                    if (n < 0) throw IOException("body cut short")
                    read += n
                }
                val note = try {
                    parse(String(body, Charsets.UTF_8))
                } catch (e: Exception) {
                    null
                } ?: return reply(out, 400, "Give a title or a message.")
                reply(out, 200, "OK")
                // The picture comes after the reply: a slow camera shouldn't make the sender wait.
                CueAlerts.pushed(ctx, KEY, note.title, note.message, note.seconds * 1000L, note.image?.let(::fetchImage))
            }
            PiPupRoute.NOT_FOUND -> reply(out, 404, "Not found. Send POST /notify.")
        }
    }

    private const val KEY = "pipup"
    private const val MAX_BODY = 64 * 1024
    private const val MAX_IMAGE = 4 * 1024 * 1024

    private fun parse(json: String): PiPupNote? {
        val o = JSONObject(json)
        val image = o.optJSONObject("media")?.optJSONObject("image")?.optString("uri")
        return pipupNote(o.optString("title"), o.optString("message"), o.optInt("duration", 0), image)
    }

    /** The popup's picture (a doorbell camera's snapshot, mostly), made small enough for the card. */
    private fun fetchImage(uri: String): Bitmap? = try {
        val c = URL(uri).openConnection() as HttpURLConnection
        c.connectTimeout = 4_000
        c.readTimeout = 6_000
        c.instanceFollowRedirects = true
        try {
            if (c.responseCode !in 200..299) null else c.inputStream.use { stream ->
                val bytes = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    bytes.write(buf, 0, n)
                    if (bytes.size() > MAX_IMAGE) return null
                }
                val data = bytes.toByteArray()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 640) sample *= 2
                BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
        throw IOException("header line too long")
    }

    private fun reply(out: OutputStream, status: Int, body: String) {
        val bytes = body.toByteArray()
        val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 404 -> "Not Found"; 413 -> "Payload Too Large"; else -> "Unsupported Media Type" }
        out.write(("HTTP/1.1 $status $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray())
        out.write(bytes)
        out.flush()
    }
}

internal enum class PiPupRoute { NOTIFY, CANCEL, STATUS, NOT_FOUND }

/** PiPup's paths: POST /notify shows a popup, POST /cancel takes it away, GET / says the server is there. */
internal fun pipupRoute(method: String, path: String) = when {
    method == "POST" && path == "/notify" -> PiPupRoute.NOTIFY
    method == "POST" && path == "/cancel" -> PiPupRoute.CANCEL
    method == "GET" && (path == "/" || path == "/notify") -> PiPupRoute.STATUS
    else -> PiPupRoute.NOT_FOUND
}

internal class PiPupNote(val title: String, val message: String?, val seconds: Int, val image: String?)

/**
 * A popup from PiPup's fields, or null with nothing to show. A popup without a title uses its message as the title,
 * like Cue's other alerts. [duration] is PiPup's, in seconds: 0 or less is PiPup's default of 30, and Cue keeps it
 * between 3 s and 10 min. Only http and https pictures are fetched.
 */
internal fun pipupNote(title: String?, message: String?, duration: Int, image: String?): PiPupNote? {
    val t = title?.trim().orEmpty()
    val m = message?.trim().orEmpty()
    if (t.isEmpty() && m.isEmpty()) return null
    val seconds = if (duration <= 0) 30 else duration.coerceIn(3, 600)
    val picture = image?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    return if (t.isEmpty()) PiPupNote(m, null, seconds, picture) else PiPupNote(t, m.ifEmpty { null }, seconds, picture)
}
