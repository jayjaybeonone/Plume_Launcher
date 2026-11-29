package dev.plume

import android.content.Context
import android.util.AtomicFile
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream

/** One M3U playlist the user added. A fresh link can replace [url] and the favourites stay (they key on the channel). */
internal data class IptvPlaylist(
    val id: String,
    val name: String,
    val url: String,
    /** The XMLTV guide link the user typed; blank: the one the playlist names, if any. */
    val guideUrl: String = "",
    val updatedAt: Long = 0,
    val channels: Int = 0,
    /** Why the last refresh failed; the channels from before still play. */
    val error: String? = null,
)

internal data class IptvChannel(
    /** Stable across fresh links: playlist id + tvg-id (or the name). */
    val key: String,
    val name: String,
    val url: String,
    val logo: String = "",
    val group: String = "",
    val tvgId: String = "",
    val userAgent: String = "",
    val referrer: String = "",
    /** "720p", "Geo-blocked": the bits some lists add to names, shown apart. */
    val tags: String = "",
) {
    /** A channel can be in several groups ("Movies;Series"). */
    val groups get() = group.split(';').map { it.trim() }.filter { it.isNotEmpty() && !it.equals("Undefined", true) }
}

/** Times are seconds since 1970. */
internal data class Programme(val title: String, val start: Long, val stop: Long, val desc: String = "") {
    fun on(now: Long) = start <= now && now < stop
    fun progress(now: Long) = ((now - start).toFloat() / (stop - start).coerceAtLeast(1)).coerceIn(0f, 1f)
}

/** A "Remind me" on a programme. [start] in seconds. */
internal data class IptvReminder(val channelKey: String, val channel: String, val title: String, val start: Long) {
    val id get() = "$channelKey@$start"
}

/** A failure worded for the person holding the remote. */
internal class IptvException(message: String) : IOException(message)

// ---------- M3U ----------

internal object M3u {
    private val tagPattern = Regex("""\s*(?:\((\d{3,4}p)\)|\[([^]]+)])""")
    private val attr = Regex("""([A-Za-z0-9_-]+)="([^"]*)"""")

    class Result(val channels: List<IptvChannel>, val guideUrl: String)

    /** Reads an M3U (or m3u_plus) playlist. Throws [IptvException] when it is not one. */
    fun parse(input: InputStream, playlistId: String, limit: Int = 60_000): Result {
        var guideUrl = ""
        var name: String? = null
        var attrs: Map<String, String> = emptyMap()
        var group = ""
        var userAgent = ""
        var referrer = ""
        var sawExtinf = false
        val channels = ArrayList<IptvChannel>()
        val keys = HashMap<String, Int>()
        input.bufferedReader().useLines { lines ->
            for (raw in lines) {
                if (channels.size >= limit) break
                val line = raw.trim().removePrefix("\uFEFF")
                when {
                    line.isEmpty() -> Unit
                    line.startsWith("#EXTM3U") -> {
                        val a = attributes(line)
                        guideUrl = (a["url-tvg"] ?: a["x-tvg-url"] ?: "").split(',').first().trim()
                    }
                    line.startsWith("#EXTINF", ignoreCase = true) -> {
                        sawExtinf = true
                        val comma = titleComma(line)
                        attrs = attributes(if (comma >= 0) line.substring(0, comma) else line)
                        name = (if (comma >= 0) line.substring(comma + 1).trim() else "").ifBlank { attrs["tvg-name"].orEmpty() }
                        group = attrs["group-title"].orEmpty()
                    }
                    line.startsWith("#EXTGRP:") -> group = line.removePrefix("#EXTGRP:").trim()
                    line.startsWith("#EXTVLCOPT:") -> {
                        val opt = line.removePrefix("#EXTVLCOPT:")
                        if (opt.startsWith("http-user-agent=")) userAgent = opt.substringAfter('=')
                        if (opt.startsWith("http-referrer=") || opt.startsWith("http-referer=")) referrer = opt.substringAfter('=')
                    }
                    line.startsWith("#") -> Unit
                    else -> {
                        // Kodi style: url|User-Agent=...&Referer=...
                        val url = line.substringBefore('|')
                        line.substringAfter('|', "").split('&').forEach { h ->
                            val k = h.substringBefore('=').lowercase()
                            val v = try { java.net.URLDecoder.decode(h.substringAfter('=', ""), "UTF-8") } catch (_: Exception) { "" }
                            if (k == "user-agent") userAgent = v
                            if (k == "referer" || k == "referrer") referrer = v
                        }
                        if (url.contains("://")) {
                            val shown = name?.ifBlank { null } ?: url.substringAfterLast('/').substringBefore('?')
                            val tags = tagPattern.findAll(shown).map { it.groupValues[1].ifEmpty { it.groupValues[2] }.trim() }.toList()
                            val title = shown.replace(tagPattern, "").trim().ifBlank { shown }
                            val tvgId = attrs["tvg-id"].orEmpty().trim()
                            val base = "$playlistId|" + tvgId.ifBlank { title }.lowercase()
                            val n = keys.merge(base, 1, Int::plus)!!
                            channels += IptvChannel(
                                key = if (n == 1) base else "$base#$n",
                                name = title,
                                url = url,
                                logo = attrs["tvg-logo"].orEmpty(),
                                group = group,
                                tvgId = tvgId,
                                userAgent = userAgent,
                                referrer = referrer,
                                tags = tags.joinToString(" · "),
                            )
                        }
                        name = null; attrs = emptyMap(); group = ""; userAgent = ""; referrer = ""
                    }
                }
            }
        }
        if (!sawExtinf && channels.isEmpty()) throw IptvException("This link is not an M3U playlist. Use the M3U (m3u_plus) link from your provider.")
        return Result(channels, guideUrl)
    }

    private fun attributes(text: String) = attr.findAll(text).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

    /** The comma before the channel name: the first one outside quotes. */
    private fun titleComma(line: String): Int {
        var quoted = false
        line.forEachIndexed { i, c ->
            if (c == '"') quoted = !quoted
            if (c == ',' && !quoted) return i
        }
        return -1
    }
}

// ---------- XMLTV guide ----------

internal object XmlTv {
    private val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    /** Seconds since 1970 from "20261126183000 +0100"; no offset means UTC. */
    fun time(value: String): Long? = try {
        val v = value.trim()
        val local = LocalDateTime.parse(v.take(14), format)
        val zone = v.drop(14).trim().takeIf { it.length == 5 }?.let { ZoneOffset.of(it.substring(0, 3) + ":" + it.substring(3)) } ?: ZoneOffset.UTC
        local.toEpochSecond(zone)
    } catch (_: Exception) {
        null
    }

    /** "CBS News (720p) [Geo-blocked]" and "CBS News HD" both become "cbsnews". */
    fun normalise(name: String) = name.lowercase()
        .replace(Regex("""\([^)]*\)|\[[^]]*]"""), "")
        .replace(Regex("[^a-z0-9]"), "")
        .removeSuffix("fhd").removeSuffix("uhd").removeSuffix("hd")

    /**
     * Reads a guide and keeps only what Live TV shows: programmes from now to [hours] ahead, for [channels].
     * A guide channel matches by tvg-id, else by its name.
     */
    fun parse(input: InputStream, channels: List<IptvChannel>, now: Long, hours: Int = 12): Map<String, List<Programme>> {
        val byId = HashMap<String, MutableList<String>>()
        val byName = HashMap<String, MutableList<String>>()
        channels.forEach { c ->
            if (c.tvgId.isNotBlank()) {
                byId.getOrPut(c.tvgId.lowercase()) { mutableListOf() } += c.key
                // iptv-org ids carry a feed ("Name.us@SD") that guides leave off.
                if ('@' in c.tvgId) byId.getOrPut(c.tvgId.substringBefore('@').lowercase()) { mutableListOf() } += c.key
            }
            byName.getOrPut(normalise(c.name)) { mutableListOf() } += c.key
        }
        val idToKeys = HashMap<String, List<String>>()
        val out = HashMap<String, MutableList<Programme>>()
        val until = now + hours * 3600L
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)
        var channelId: String? = null
        var keys: List<String>? = null
        var start = 0L
        var stop = 0L
        var title = ""
        var desc = ""
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "channel" -> {
                        channelId = parser.getAttributeValue(null, "id")
                        channelId?.let { id -> byId[id.lowercase()]?.let { idToKeys[id] = it } }
                    }
                    "display-name" -> channelId?.let { id ->
                        if (id !in idToKeys) byName[normalise(parser.nextText())]?.let { idToKeys[id] = it }
                    }
                    "programme" -> {
                        val id = parser.getAttributeValue(null, "channel")
                        val s = time(parser.getAttributeValue(null, "start").orEmpty())
                        val e = time(parser.getAttributeValue(null, "stop").orEmpty())
                        keys = if (id != null && s != null && e != null && e > now && s < until) idToKeys[id] ?: byId[id.lowercase()] else null
                        start = s ?: 0; stop = e ?: 0; title = ""; desc = ""
                    }
                    "title" -> if (keys != null && title.isEmpty()) title = parser.nextText().trim()
                    "desc" -> if (keys != null && desc.isEmpty()) desc = parser.nextText().trim().take(280)
                }
            } else if (event == XmlPullParser.END_TAG) {
                when (parser.name) {
                    "channel" -> channelId = null
                    "programme" -> {
                        keys?.forEach { k ->
                            val list = out.getOrPut(k) { mutableListOf() }
                            if (list.size < 12) list += Programme(title, start, stop, desc)
                        }
                        keys = null
                    }
                }
            }
            event = parser.next()
        }
        return out.mapValues { (_, v) -> v.sortedBy { it.start } }
    }
}

/** Free guides to offer when a playlist names none. Matching falls back to names, so ids need not agree. */
internal object GuideSources {
    class Source(val name: String, val url: String)

    val all = listOf(
        Source("EPGShare01 · USA", "https://epgshare01.online/epgshare01/epg_ripper_US1.xml.gz"),
        Source("EPGShare01 · USA locals", "https://epgshare01.online/epgshare01/epg_ripper_US2.xml.gz"),
        Source("Pluto TV · USA", "https://i.mjh.nz/PlutoTV/us.xml.gz"),
        Source("Samsung TV Plus · USA", "https://i.mjh.nz/SamsungTVPlus/us.xml.gz"),
        Source("Plex · USA", "https://i.mjh.nz/Plex/us.xml.gz"),
        Source("EPGShare01 · Mexico", "https://epgshare01.online/epgshare01/epg_ripper_MX1.xml.gz"),
        Source("EPGShare01 · Spain", "https://epgshare01.online/epgshare01/epg_ripper_ES1.xml.gz"),
        Source("EPGShare01 · UK", "https://epgshare01.online/epgshare01/epg_ripper_UK1.xml.gz"),
    )

    /** iptv-org style lists ("Name.us@SD") have no guide of their own: the guides for their main country. */
    fun suggestFor(channels: List<IptvChannel>): List<String> {
        val countries = channels.map { it.tvgId.substringBefore('@').substringAfterLast('.', "").lowercase() }.filter { it.length == 2 }
        if (countries.isEmpty()) return emptyList()
        return when (countries.groupingBy { it }.eachCount().maxBy { it.value }.key) {
            "us" -> listOf(all[0].url, all[2].url, all[3].url)
            "mx" -> listOf(all[5].url)
            "es" -> listOf(all[6].url)
            "uk", "gb" -> listOf(all[7].url)
            else -> emptyList()
        }
    }
}

/** What a channel shows at [now] and after, from the guide. */
internal fun nowAndNext(programmes: List<Programme>, now: Long): Pair<Programme?, Programme?> {
    val current = programmes.firstOrNull { it.on(now) }
    val next = programmes.firstOrNull { it.start >= (current?.stop ?: now) }
    return current to next
}

/** The last channels watched, newest first, at most [max], without repeats. */
internal fun recentChannels(recent: List<String>, watched: String, max: Int = 12) = (listOf(watched) + recent.filter { it != watched }).take(max)

/** Channel [index] moved [by], wrapping round the list of [size]. */
internal fun zap(index: Int, by: Int, size: Int) = if (size <= 0) 0 else (((index + by) % size) + size) % size

// ---------- Storage and downloads ----------

/**
 * Playlists, their channels and the guide, in Plume's files (iptv/). Loaded once per process and kept in memory,
 * so Live TV and the player share them. Everything that touches the network or the disk runs off the main thread.
 */
internal object IptvStore {
    @Volatile var playlists: List<IptvPlaylist> = emptyList(); private set
    @Volatile var channels: List<IptvChannel> = emptyList(); private set
    @Volatile var guide: Map<String, List<Programme>> = emptyMap(); private set
    @Volatile var guideAt = 0L; private set
    @Volatile private var loaded = false

    private fun dir(ctx: Context) = File(ctx.filesDir, "iptv").apply { mkdirs() }
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("iptv", Context.MODE_PRIVATE)

    @Synchronized fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val d = dir(ctx)
        playlists = readJson(File(d, "playlists.json"))?.let(::JSONArray)?.let { a -> (0 until a.length()).map { playlist(a.getJSONObject(it)) } }.orEmpty()
        channels = playlists.flatMap { p -> readJson(File(d, "ch_${p.id}.json"))?.let(::JSONArray)?.let { a -> (0 until a.length()).map { channel(a.getJSONObject(it)) } }.orEmpty() }
        readJson(File(d, "guide.json"))?.let(::JSONObject)?.let { o ->
            guideAt = o.optLong("at")
            val g = o.optJSONObject("g") ?: JSONObject()
            guide = g.keys().asSequence().associateWith { k ->
                val a = g.getJSONArray(k)
                (0 until a.length()).map { i -> a.getJSONArray(i).let { p -> Programme(p.getString(0), p.getLong(1), p.getLong(2), p.optString(3)) } }
            }
        }
    }

    // ---- the user's own lists (prefs "iptv") ----

    fun favourites(ctx: Context): Set<String> = prefs(ctx).getStringSet("favourites", null).orEmpty()
    fun setFavourite(ctx: Context, key: String, on: Boolean) =
        prefs(ctx).edit().putStringSet("favourites", if (on) favourites(ctx) + key else favourites(ctx) - key).apply()

    fun recent(ctx: Context): List<String> = prefs(ctx).getString("recent", null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
    fun last(ctx: Context): String? = recent(ctx).firstOrNull()
    fun watched(ctx: Context, key: String) = prefs(ctx).edit().putString("recent", recentChannels(recent(ctx), key).joinToString("\n")).apply()

    fun reminders(ctx: Context): List<IptvReminder> = prefs(ctx).getString("reminders", null)?.let { s ->
        try {
            val a = JSONArray(s)
            (0 until a.length()).map { a.getJSONObject(it) }.map { IptvReminder(it.getString("k"), it.getString("c"), it.getString("t"), it.getLong("s")) }
        } catch (_: Exception) { null }
    }.orEmpty().filter { it.start * 1000 > System.currentTimeMillis() - 3_600_000 }

    fun saveReminders(ctx: Context, list: List<IptvReminder>) = prefs(ctx).edit().putString("reminders", JSONArray(list.map {
        JSONObject().put("k", it.channelKey).put("c", it.channel).put("t", it.title).put("s", it.start)
    }).toString()).apply()

    // ---- playlists ----

    /** Adds or replaces [p] and downloads its channels, then its guide. Not on the main thread. */
    fun refresh(ctx: Context, p: IptvPlaylist): IptvPlaylist {
        load(ctx)
        val updated = try {
            val result = open(p.url, 60_000) { M3u.parse(it, p.id) }
            if (result.channels.isEmpty()) throw IptvException("The playlist has no channels.")
            writeJson(File(dir(ctx), "ch_${p.id}.json"), JSONArray(result.channels.map(::json)).toString())
            synchronized(this) { channels = channels.filter { !it.key.startsWith("${p.id}|") } + result.channels }
            p.copy(updatedAt = System.currentTimeMillis(), channels = result.channels.size, error = null,
                guideUrl = p.guideUrl.ifBlank { result.guideUrl })
        } catch (e: IOException) {
            p.copy(error = e.message ?: e.javaClass.simpleName)
        }
        savePlaylists(ctx, playlists.filter { it.id != p.id } + updated)
        if (updated.error == null) try { refreshGuide(ctx) } catch (_: Exception) {}
        return updated
    }

    fun remove(ctx: Context, id: String) {
        load(ctx)
        File(dir(ctx), "ch_$id.json").delete()
        synchronized(this) { channels = channels.filter { !it.key.startsWith("$id|") } }
        savePlaylists(ctx, playlists.filter { it.id != id })
    }

    /** Every guide the playlists name or the user typed (else the suggested ones), for 12 hours. Not on the main thread. */
    fun refreshGuide(ctx: Context) {
        val urls = playlists.map { it.guideUrl }.filter { it.isNotBlank() }.ifEmpty { GuideSources.suggestFor(channels) }.distinct()
        if (urls.isEmpty()) return
        val now = System.currentTimeMillis() / 1000
        val all = HashMap<String, List<Programme>>()
        var failure: Exception? = null
        for (url in urls) try {
            all.putAll(open(url, 120_000) { XmlTv.parse(it, channels, now) })
        } catch (e: Exception) {
            failure = e
        }
        if (all.isEmpty() && failure != null) throw failure
        guide = all
        guideAt = System.currentTimeMillis()
        val g = JSONObject()
        all.forEach { (k, list) -> g.put(k, JSONArray(list.map { JSONArray().put(it.title).put(it.start).put(it.stop).put(it.desc) })) }
        writeJson(File(dir(ctx), "guide.json"), JSONObject().put("at", guideAt).put("g", g).toString())
    }

    /** The guide is older than 6 hours, or there is none yet. */
    fun guideStale() = System.currentTimeMillis() - guideAt > 6 * 3_600_000L

    private fun savePlaylists(ctx: Context, list: List<IptvPlaylist>) {
        playlists = list
        writeJson(File(dir(ctx), "playlists.json"), JSONArray(list.map {
            JSONObject().put("id", it.id).put("name", it.name).put("url", it.url).put("guide", it.guideUrl)
                .put("at", it.updatedAt).put("n", it.channels).put("err", it.error ?: JSONObject.NULL)
        }).toString())
    }

    private fun playlist(o: JSONObject) = IptvPlaylist(o.getString("id"), o.getString("name"), o.getString("url"), o.optString("guide"),
        o.optLong("at"), o.optInt("n"), o.optString("err").takeIf { !o.isNull("err") && it.isNotEmpty() })

    private fun json(c: IptvChannel) = JSONObject().put("k", c.key).put("n", c.name).put("u", c.url).put("l", c.logo).put("g", c.group)
        .put("i", c.tvgId).put("a", c.userAgent).put("r", c.referrer).put("t", c.tags)

    private fun channel(o: JSONObject) = IptvChannel(o.getString("k"), o.getString("n"), o.getString("u"), o.optString("l"), o.optString("g"),
        o.optString("i"), o.optString("a"), o.optString("r"), o.optString("t"))

    private fun readJson(f: File): String? = try { AtomicFile(f).readFully().decodeToString() } catch (_: IOException) { null }

    private fun writeJson(f: File, text: String) {
        val file = AtomicFile(f)
        val out = file.startWrite()
        try {
            out.write(text.toByteArray())
            file.finishWrite(out)
        } catch (e: IOException) {
            file.failWrite(out)
        }
    }

    private fun <T> open(url: String, timeoutMs: Int, read: (InputStream) -> T): T {
        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw IptvException("That does not look like a web link.")
        }
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            // Many IPTV panels refuse unknown clients; this is what VLC sends.
            conn.setRequestProperty("User-Agent", IPTV_AGENT)
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                throw IptvException("The server did not answer (${e.message ?: e.javaClass.simpleName}).")
            }
            if (code in listOf(401, 403, 404, 410, 451, 512, 513, 884))
                throw IptvException("The server said no (HTTP $code). The link has probably expired. Add a fresh one.")
            if (code !in 200..299) throw IptvException("The server answered HTTP $code. Try again later.")
            val stream = BufferedInputStream(conn.inputStream, 64 * 1024)
            stream.mark(2)
            val gzip = stream.read() == 0x1f && stream.read() == 0x8b
            stream.reset()
            return (if (gzip) GZIPInputStream(stream, 64 * 1024) else stream).use(read)
        } finally {
            conn.disconnect()
        }
    }
}

internal const val IPTV_AGENT = "VLC/3.0.21 LibVLC/3.0.21"
