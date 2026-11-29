package dev.plume

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Plume's colours for Live TV and the player: the home screen's ink on paper, or its dark ground. */
internal class LiveInk(val dark: Boolean) {
    val bg = if (dark) MainActivity.DARK_BG else 0xFFF3F5F7.toInt()
    val text = if (dark) MainActivity.DARK_TEXT else 0xFF111214.toInt()
    val text2 = if (dark) MainActivity.DARK_TEXT_2 else 0xFF6B6F76.toInt()
    val card = if (dark) 0xFF0B0B0B.toInt() else 0xFFFFFFFF.toInt()
    val lit = if (dark) 0xFF1C1C1E.toInt() else 0xFFE4E7EB.toInt()
    fun a(color: Int, alpha: Float) = (color and 0xFFFFFF) or ((alpha * 255).toInt() shl 24)
}

/** Channel logos, small and few at a time. */
internal object Logos {
    private val cache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val failed = HashSet<String>()

    fun into(view: ImageView, url: String, px: Int) {
        view.tag = url
        cache.get(url)?.let { return view.setImageBitmap(it) }
        view.setImageDrawable(null)
        if (url.isBlank() || !url.startsWith("http") || url in failed) return
        pool.execute {
            val bmp = try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 6_000
                c.readTimeout = 8_000
                c.setRequestProperty("User-Agent", IPTV_AGENT)
                try {
                    val bytes = c.inputStream.use { it.readBytes() }
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                    var s = 1
                    while (o.outWidth / (s * 2) >= px) s *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
                } finally { c.disconnect() }
            } catch (_: Exception) { null }
            main.post {
                if (bmp == null) failed += url else cache.put(url, bmp)
                if (view.tag == url && bmp != null) view.setImageBitmap(bmp)
            }
        }
    }
}

internal fun liveClock(ctx: Context, sec: Long): String =
    android.text.format.DateFormat.getTimeFormat(ctx).format(java.util.Date(sec * 1000))

/** What the player zaps through: set just before it opens. */
internal object PlayerSession {
    var channels: List<IptvChannel> = emptyList()
    var index = 0

    /** The player on one channel, in the list it came from (or all channels). */
    fun open(ctx: Context, list: List<IptvChannel>, key: String?, dark: Boolean) {
        IptvStore.load(ctx)
        val from = list.ifEmpty { IptvStore.channels }
        val at = from.indexOfFirst { it.key == key }
        if (from.isEmpty()) return
        channels = from
        index = at.coerceAtLeast(0)
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("dark", dark)
            .apply { if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
    }
}

/**
 * Live TV: channel groups on the left, the channels in the middle, and on the right the focused channel's guide,
 * where OK on a later programme sets a reminder. OK on a channel plays it; holding OK makes it a favourite.
 * It opens on the last channel watched.
 */
class LiveTvActivity : Activity() {
    private lateinit var ink: LiveInk
    private lateinit var groups: LinearLayout
    private lateinit var list: ListView
    private lateinit var detail: LinearLayout
    private lateinit var status: TextView
    private lateinit var empty: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private var group = ALL
    private var shown: List<IptvChannel> = emptyList()
    private var busy = AtomicBoolean(false)
    private var transfer: TmdbKeyTransfer? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val serif by lazy { try { resources.getFont(R.font.clock_serif) } catch (_: Exception) { Typeface.SERIF } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ink = LiveInk(intent.getBooleanExtra("dark", true))
        IptvStore.load(this)
        window.decorView.setBackgroundColor(ink.bg)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(48), dp(27), dp(48), dp(24))
            setBackgroundColor(ink.bg)
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(text(getString(R.string.live_tv), 34f).apply { typeface = serif })
        status = text("", 13f, ink.text2).apply { maxLines = 2; setPadding(0, dp(2), 0, dp(14)) }
        left.addView(status)
        groups = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(groups) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(left, LinearLayout.LayoutParams(dp(200), MATCH_PARENT))

        val middle = FrameLayout(this)
        list = ListView(this).apply {
            divider = null
            dividerHeight = dp(4)
            selector = rounded(ink.lit, 12)
            setDrawSelectorOnTop(false)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(8))
            onItemClickListener = AdapterView.OnItemClickListener { _, _, i, _ -> play(i) }
            onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, i, _ -> toggleFavourite(i); true }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, i: Int, id: Long) = showDetail(shown.getOrNull(i))
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        }
        middle.addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        middle.addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(middle, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(20) })

        detail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(8), 0, 0) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(detail) },
            LinearLayout.LayoutParams(dp(300), MATCH_PARENT).apply { marginStart = dp(24) })
        setContentView(root)

        group = if (IptvStore.recent(this).isNotEmpty()) RECENT else ALL
        render(focusKey = IptvStore.last(this))
        if (IptvStore.playlists.isNotEmpty() && IptvStore.guideStale()) refreshGuide(quiet = true)
    }

    override fun onResume() {
        super.onResume()
        if (::list.isInitialized) (list.adapter as? BaseAdapter)?.notifyDataSetChanged() // now playing moved on
    }

    override fun onDestroy() {
        transfer?.stop()
        super.onDestroy()
    }

    // ---------- groups ----------

    private fun groupNames(): List<Pair<String, String>> {
        val ctx = this
        val favs = IptvStore.favourites(ctx)
        val counts = HashMap<String, Int>()
        IptvStore.channels.forEach { c -> c.groups.forEach { counts.merge(it, 1, Int::plus) } }
        return listOfNotNull(
            (RECENT to getString(R.string.live_recent)).takeIf { IptvStore.recent(ctx).isNotEmpty() },
            (FAVOURITES to getString(R.string.live_favourites)).takeIf { favs.isNotEmpty() },
            ALL to getString(R.string.live_all, IptvStore.channels.size),
        ) + counts.entries.sortedByDescending { it.value }.take(40).map { "g:${it.key}" to it.key }
    }

    private fun channelsIn(g: String): List<IptvChannel> {
        val all = IptvStore.channels
        return when {
            g == ALL -> all
            g == FAVOURITES -> IptvStore.favourites(this).let { f -> all.filter { it.key in f } }
            g == RECENT -> IptvStore.recent(this).mapNotNull { k -> all.firstOrNull { it.key == k } }
            g.startsWith("g:") -> g.removePrefix("g:").let { name -> all.filter { name in it.groups } }
            else -> all
        }
    }

    private fun render(focusKey: String? = null) {
        groups.removeAllViews()
        val names = groupNames()
        if (names.none { it.first == group }) group = ALL
        val noLists = IptvStore.playlists.isEmpty()
        if (!noLists) names.forEach { (key, name) -> groups.addView(pill(name, key == group) { pickGroup(key) }) }
        groups.addView(pill(getString(R.string.live_playlists), false) { managePlaylists() }.apply { setPadding(paddingLeft, dp(10), paddingRight, dp(10)) })
        if (!noLists) groups.addView(pill(getString(R.string.live_refresh_guide), false) { refreshGuide(quiet = false) })
        status.text = statusLine()
        shown = channelsIn(group)
        list.adapter = Channels()
        val showEmpty = noLists || shown.isEmpty()
        empty.visibility = if (showEmpty) View.VISIBLE else View.GONE
        list.visibility = if (showEmpty) View.GONE else View.VISIBLE
        if (noLists) emptyState() else if (shown.isEmpty()) emptyGroup()
        val at = shown.indexOfFirst { it.key == focusKey }.coerceAtLeast(0)
        if (!showEmpty) {
            list.setSelection(at)
            list.requestFocus()
            showDetail(shown.getOrNull(at))
        } else {
            detail.removeAllViews()
            (empty.getChildAt(empty.childCount - 1) ?: groups.getChildAt(0))?.requestFocus()
        }
    }

    private fun statusLine(): String {
        val p = IptvStore.playlists
        if (p.isEmpty()) return getString(R.string.live_no_playlist)
        val err = p.firstNotNullOfOrNull { it.error }
        return err ?: if (IptvStore.guide.isEmpty()) getString(R.string.live_no_guide)
            else getString(R.string.live_guide_at, liveClock(this, IptvStore.guideAt / 1000))
    }

    private fun pickGroup(key: String) {
        group = key
        render()
    }

    private fun emptyState() {
        empty.removeAllViews()
        empty.addView(text(getString(R.string.live_empty_title), 26f).apply { typeface = serif; gravity = Gravity.CENTER })
        empty.addView(text(getString(R.string.live_empty_body), 15f, ink.text2).apply {
            maxLines = 5; gravity = Gravity.CENTER; setPadding(dp(24), dp(8), dp(24), dp(20))
        })
        empty.addView(button(getString(R.string.live_add_playlist)) { addPlaylist() })
    }

    private fun emptyGroup() {
        empty.removeAllViews()
        empty.addView(text(getString(R.string.live_group_empty), 15f, ink.text2).apply { gravity = Gravity.CENTER; maxLines = 3 })
    }

    // ---------- channels ----------

    private inner class Channels : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convert: View?, parent: ViewGroup?): View {
            val row = convert as? LinearLayout ?: LinearLayout(this@LiveTvActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(text("", 13f, ink.text2).apply { typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(dp(44), WRAP_CONTENT))
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, 0, 0)
                    addView(text("", 16f))
                    addView(text("", 13f, ink.text2))
                    addView(View(context), LinearLayout.LayoutParams(dp(160), dp(3)).apply { topMargin = dp(5) })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(text("", 14f, ink.text2))
            }
            val c = shown[i]
            val now = System.currentTimeMillis() / 1000
            val (current, _) = nowAndNext(IptvStore.guide[c.key].orEmpty(), now)
            (row.getChildAt(0) as TextView).text = "${i + 1}"
            Logos.into(row.getChildAt(1) as ImageView, c.logo, dp(40))
            val texts = row.getChildAt(2) as LinearLayout
            (texts.getChildAt(0) as TextView).text = c.name
            (texts.getChildAt(1) as TextView).apply {
                text = current?.title ?: c.tags.ifEmpty { c.groups.firstOrNull().orEmpty() }
                visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
            texts.getChildAt(2).apply {
                visibility = if (current == null) View.GONE else View.VISIBLE
                if (current != null) background = progress(current.progress(now))
            }
            (row.getChildAt(3) as TextView).text = if (c.key in IptvStore.favourites(this@LiveTvActivity)) "★" else ""
            return row
        }
    }

    private fun play(i: Int) {
        val c = shown.getOrNull(i) ?: return
        PlayerSession.open(this, shown, c.key, ink.dark)
    }

    private fun toggleFavourite(i: Int) {
        val c = shown.getOrNull(i) ?: return
        val on = c.key !in IptvStore.favourites(this)
        IptvStore.setFavourite(this, c.key, on)
        toast(getString(if (on) R.string.live_fav_added else R.string.live_fav_removed, c.name))
        if (group == FAVOURITES || group == ALL && on && IptvStore.favourites(this).size == 1) render(focusKey = c.key)
        else (list.adapter as BaseAdapter).notifyDataSetChanged()
    }

    // ---------- the guide for one channel ----------

    private fun showDetail(c: IptvChannel?) {
        detail.removeAllViews()
        c ?: return
        val now = System.currentTimeMillis() / 1000
        val programmes = IptvStore.guide[c.key].orEmpty().filter { it.stop > now }
        detail.addView(ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START; Logos.into(this, c.logo, dp(96)) },
            LinearLayout.LayoutParams(dp(96), dp(56)))
        detail.addView(text(c.name, 22f).apply { typeface = serif; maxLines = 2; setPadding(0, dp(8), 0, 0) })
        listOf(c.tags, c.groups.joinToString(" · ")).filter { it.isNotEmpty() }.forEach { detail.addView(text(it, 13f, ink.text2)) }
        if (programmes.isEmpty()) {
            detail.addView(text(getString(R.string.live_no_listing), 14f, ink.text2).apply { maxLines = 4; setPadding(0, dp(16), 0, 0) })
            return
        }
        val reminders = IptvStore.reminders(this).map { it.id }.toSet()
        programmes.take(8).forEachIndexed { i, p ->
            val on = p.on(now)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isFocusable = !on
                background = focusBackground()
            }
            row.addView(text(if (on) getString(R.string.live_now) + " · " + liveClock(this, p.start) + "–" + liveClock(this, p.stop)
                else liveClock(this, p.start), 12f, ink.text2))
            row.addView(text(p.title, if (on) 17f else 15f).apply { maxLines = 2 })
            if (on) {
                row.addView(View(this), LinearLayout.LayoutParams(dp(200), dp(3)).apply { topMargin = dp(6); bottomMargin = dp(4) })
                row.getChildAt(2).background = progress(p.progress(now))
                if (p.desc.isNotEmpty()) row.addView(text(p.desc, 13f, ink.text2).apply { maxLines = 4 })
            } else {
                val id = IptvReminder(c.key, c.name, p.title, p.start).id
                val bell = text(if (id in reminders) getString(R.string.live_reminder_set) else "", 12f, ink.text)
                row.addView(bell)
                row.setOnClickListener {
                    val set = IptvReminders.toggle(this, IptvReminder(c.key, c.name, p.title, p.start))
                    bell.text = if (set) getString(R.string.live_reminder_set) else ""
                    toast(getString(if (set) R.string.live_reminder_on else R.string.live_reminder_off, p.title))
                }
            }
            detail.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(if (i == 0) 16 else 4) })
        }
        if (programmes.size > 1) detail.addView(text(getString(R.string.live_remind_hint), 12f, ink.text2).apply { maxLines = 2; setPadding(dp(10), dp(8), 0, 0) })
    }

    // ---------- playlists ----------

    private fun managePlaylists() {
        transfer?.stop()
        transfer = null
        empty.removeAllViews()
        list.visibility = View.GONE
        empty.visibility = View.VISIBLE
        detail.removeAllViews()
        empty.addView(text(getString(R.string.live_playlists), 26f).apply { typeface = serif; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(12)) })
        IptvStore.playlists.forEach { p ->
            val sub = p.error ?: getString(R.string.live_playlist_info, p.channels, liveClock(this, p.updatedAt / 1000))
            empty.addView(button("${p.name}\n$sub") { playlistMenu(p) }.apply { maxLines = 3 })
        }
        empty.addView(button(getString(R.string.live_add_playlist)) { addPlaylist() })
        empty.addView(button(getString(R.string.live_done)) { render(focusKey = IptvStore.last(this)) })
        empty.getChildAt(1)?.requestFocus()
    }

    private fun playlistMenu(p: IptvPlaylist) {
        empty.removeAllViews()
        empty.addView(text(p.name, 26f).apply { typeface = serif; gravity = Gravity.CENTER })
        empty.addView(text(p.url, 12f, ink.text2).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(12)) })
        empty.addView(button(getString(R.string.live_refresh)) { download(p) })
        empty.addView(button(getString(R.string.live_new_link)) { askLink(p.name, p.url) { url -> download(p.copy(url = url)) } })
        empty.addView(button(getString(R.string.live_guide_link)) { askGuide(p) })
        empty.addView(button(getString(R.string.live_remove)) {
            Thread { IptvStore.remove(this, p.id); ui.post { if (!isDestroyed) managePlaylists() } }.start()
        })
        empty.addView(button(getString(R.string.live_back)) { managePlaylists() })
        empty.getChildAt(2).requestFocus()
    }

    private fun addPlaylist() {
        val n = IptvStore.playlists.size + 1
        askLink(getString(R.string.live_playlist_n, n), "") { url ->
            download(IptvPlaylist(id = "p${System.currentTimeMillis().toString(36)}", name = playlistName(url, n), url = url))
        }
    }

    private fun playlistName(url: String, n: Int) = try {
        Uri.parse(url).host?.removePrefix("www.")?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) { null } ?: getString(R.string.live_playlist_n, n)

    /** A link, typed on the TV or sent from a phone (QR code). [done] gets an http(s) link. */
    private fun askLink(title: String, current: String, done: (String) -> Unit) {
        empty.removeAllViews()
        list.visibility = View.GONE
        empty.visibility = View.VISIBLE
        detail.removeAllViews()
        empty.addView(text(title, 26f).apply { typeface = serif; gravity = Gravity.CENTER })
        empty.addView(text(getString(R.string.live_link_help), 14f, ink.text2).apply { maxLines = 3; gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(12)) })
        val field = EditText(this).apply {
            setText(current)
            hint = "https://…/playlist.m3u"
            setTextColor(ink.text)
            setHintTextColor(ink.text2)
            textSize = 15f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = rounded(ink.card, 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val accept = {
            val url = field.text.toString().trim()
            if (url.startsWith("http://") || url.startsWith("https://")) done(url) else toast(getString(R.string.live_bad_link))
        }
        field.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { accept(); true } else false }
        empty.addView(field, LinearLayout.LayoutParams(dp(440), WRAP_CONTENT))
        empty.addView(button(getString(R.string.live_use_link)) { accept() })
        val qr = ImageView(this)
        empty.addView(button(getString(R.string.live_from_phone)) { phoneLink(qr, done) })
        empty.addView(qr, LinearLayout.LayoutParams(dp(150), dp(150)).apply { topMargin = dp(8) })
        empty.addView(button(getString(R.string.live_back)) { transfer?.stop(); transfer = null; if (IptvStore.playlists.isEmpty()) render() else managePlaylists() })
        field.requestFocus()
    }

    private fun phoneLink(qr: ImageView, done: (String) -> Unit) {
        transfer?.stop()
        val address = lanAddress() ?: return toast(getString(R.string.connect_network))
        transfer = try {
            TmdbKeyTransfer(address, LINK_FORM) { sent -> val url = formLink(sent); ui.post { if (!isDestroyed) { transfer = null; done(url) } } }
        } catch (_: Exception) {
            return toast(getString(R.string.tmdb_phone_unavailable))
        }
        qr.setImageBitmap(qrCode(transfer!!.url, dp(150)))
        toast(getString(R.string.tmdb_scan))
    }

    private fun askGuide(p: IptvPlaylist) {
        empty.removeAllViews()
        empty.addView(text(getString(R.string.live_guide_link), 26f).apply { typeface = serif; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(10)) })
        val options = listOf(getString(R.string.live_guide_auto) to "") + GuideSources.all.map { it.name to it.url }
        options.forEach { (name, url) ->
            empty.addView(button(if (url == p.guideUrl) "✓  $name" else name) { saveGuide(p, url) }.apply { textSize = 14f })
        }
        empty.addView(button(getString(R.string.live_guide_type)) { askLink(getString(R.string.live_guide_link), p.guideUrl) { saveGuide(p, it) } })
        empty.getChildAt(1).requestFocus()
    }

    private fun saveGuide(p: IptvPlaylist, url: String) {
        download(p.copy(guideUrl = url))
    }

    private fun download(p: IptvPlaylist) {
        if (!busy.compareAndSet(false, true)) return
        transfer?.stop()
        transfer = null
        empty.removeAllViews()
        list.visibility = View.GONE
        empty.visibility = View.VISIBLE
        empty.addView(text(getString(R.string.live_loading), 18f).apply { gravity = Gravity.CENTER })
        Thread {
            val result = IptvStore.refresh(this, p)
            ui.post {
                busy.set(false)
                if (isDestroyed) return@post
                if (result.error != null) toast(result.error, long = true)
                else {
                    toast(getString(R.string.live_loaded, result.channels))
                    LiveTvBar.added(this)
                }
                render(focusKey = IptvStore.last(this))
            }
        }.start()
    }

    private fun refreshGuide(quiet: Boolean) {
        if (!busy.compareAndSet(false, true)) return
        if (!quiet) toast(getString(R.string.live_loading_guide))
        Thread {
            val error = try { IptvStore.refreshGuide(this); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
            ui.post {
                busy.set(false)
                if (isDestroyed) return@post
                if (error != null && !quiet) toast(error, long = true)
                val key = shown.getOrNull(list.selectedItemPosition)?.key
                if (empty.visibility == View.GONE || IptvStore.playlists.isEmpty()) render(focusKey = key) else status.text = statusLine()
            }
        }.start()
    }

    // ---------- small views ----------

    private fun text(s: String, size: Float, color: Int = ink.text) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { cornerRadius = dp(r).toFloat(); setColor(color) }

    private fun focusBackground() = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(ink.lit, 12))
        addState(intArrayOf(), rounded(0, 12))
    }

    private fun pill(s: String, chosen: Boolean, click: () -> Unit) = text(s, 15f, if (chosen) ink.text else ink.text2).apply {
        isFocusable = true
        setPadding(dp(12), dp(7), dp(12), dp(7))
        if (chosen) typeface = Typeface.DEFAULT_BOLD
        background = focusBackground()
        setOnClickListener { click() }
    }

    private fun button(s: String, click: () -> Unit) = text(s, 16f).apply {
        isFocusable = true
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(9), dp(18), dp(9))
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(ink.lit, 20))
            addState(intArrayOf(), rounded(ink.a(ink.card, 0.6f), 20))
        }
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(dp(380), WRAP_CONTENT).apply { topMargin = dp(6) }
    }

    private fun progress(f: Float): LayerDrawable {
        val track = rounded(ink.a(ink.text, 0.15f), 2)
        val bar = ClipDrawable(rounded(ink.text, 2), Gravity.START, ClipDrawable.HORIZONTAL).apply { level = (f * 10_000).toInt() }
        return LayerDrawable(arrayOf(track, bar))
    }

    private fun toast(s: String, long: Boolean = false) = Toast.makeText(this, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    private fun lanAddress(): java.net.InetAddress? {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        return cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
    }

    private fun qrCode(text: String, px: Int): Bitmap {
        val (m, _) = Qr.symbol(text)
        val margin = 4
        val n = m.size + margin * 2
        val scale = (px / n).coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(n * scale, n * scale, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        for (y in m.indices) for (x in m.indices) if (m[y][x]) for (dy in 0 until scale) for (dx in 0 until scale)
            bmp.setPixel((x + margin) * scale + dx, (y + margin) * scale + dy, android.graphics.Color.BLACK)
        return bmp
    }

    /** Back from a playlist page goes back to the channels; from the channels, home. */
    // Plume doesn't opt in to predictive Back, so Android still calls this for the remote's Back key.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Plume's activities take Back here, as MainActivity does")
    override fun onBackPressed() {
        transfer?.stop()
        transfer = null
        if (empty.visibility == View.VISIBLE && IptvStore.playlists.isNotEmpty() && !busy.get()) render(focusKey = IptvStore.last(this))
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // The remote's channel keys page the list, like a TV's own guide.
        if (e.action == KeyEvent.ACTION_DOWN && list.visibility == View.VISIBLE &&
            (e.keyCode == KeyEvent.KEYCODE_CHANNEL_UP || e.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN)) {
            val to = (list.selectedItemPosition + if (e.keyCode == KeyEvent.KEYCODE_CHANNEL_UP) -8 else 8).coerceIn(0, (shown.size - 1).coerceAtLeast(0))
            list.setSelection(to)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    companion object {
        const val ALL = "all"
        const val FAVOURITES = "fav"
        const val RECENT = "recent"

        internal val LINK_FORM = KeyForm("Send a playlist link", """
            <p>Paste the M3U link from your provider, or a guide (XMLTV) link.</p>
            <form method="post">
              <label for="key">Link</label>
              <input id="key" name="key" type="url" required autocomplete="off" autocapitalize="none" spellcheck="false">
              <button>Send to TV</button>
            </form>
            <p class="connection">Use trusted Wi-Fi. The connection to the TV is unencrypted.</p>
        """, 2048) { formLink(it).let { u -> u.startsWith("http://") || u.startsWith("https://") } }

        /** The form sends the link URL-encoded. */
        internal fun formLink(sent: String): String = try { java.net.URLDecoder.decode(sent, "UTF-8").trim() } catch (_: Exception) { "" }
    }
}

/** The top bar's Live TV icon: put there once, when the first playlist loads (MainActivity reads the flag). */
internal object LiveTvBar {
    fun added(ctx: Context) {
        val prefs = ctx.getSharedPreferences("home", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("live_on_bar", false)) prefs.edit().putBoolean("live_on_bar", true).putBoolean("live_bar_pending", true).apply()
    }
}

// ---------- reminders ----------

/**
 * "Remind me" on a programme: a one-shot inexact alarm, two minutes before it starts. It shows as a Cue alert, with
 * Watch, on Home and over apps. Inexact alarms need no permission and land within about a minute on an awake TV.
 */
internal object IptvReminders {
    private const val LEAD = 120L

    /** Sets or clears [r]; true when it is now set. */
    fun toggle(ctx: Context, r: IptvReminder): Boolean {
        val list = IptvStore.reminders(ctx)
        val on = list.none { it.id == r.id }
        IptvStore.saveReminders(ctx, if (on) list + r else list.filter { it.id != r.id })
        val alarms = ctx.getSystemService(AlarmManager::class.java) ?: return on
        val pi = pending(ctx, r)
        if (!on) alarms.cancel(pi) else try {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ((r.start - LEAD) * 1000).coerceAtLeast(System.currentTimeMillis() + 1_000), pi)
        } catch (_: Exception) {}
        return on
    }

    fun pending(ctx: Context, r: IptvReminder): PendingIntent = PendingIntent.getBroadcast(ctx, 0,
        Intent(ctx, ReminderReceiver::class.java)
            .setData(Uri.parse("plume-reminder://" + Uri.encode(r.id))) // one alarm per reminder
            .putExtra("key", r.channelKey).putExtra("channel", r.channel).putExtra("title", r.title).putExtra("start", r.start),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val key = intent.getStringExtra("key") ?: return
        val title = intent.getStringExtra("title").orEmpty()
        val channel = intent.getStringExtra("channel").orEmpty()
        val start = intent.getLongExtra("start", 0)
        IptvStore.saveReminders(ctx, IptvStore.reminders(ctx).filter { it.id != "$key@$start" })
        val heading = ctx.getString(R.string.live_starting, title)
        val sub = "$channel · ${liveClock(ctx, start)}"
        val dark = ctx.getSharedPreferences("home", Context.MODE_PRIVATE).getString("theme", "dark") != "light"
        val shown = CueAlerts.reminder(ctx, "tv:$key@$start", heading, sub, ctx.getString(R.string.live_watch), 5 * 60_000L) {
            PlayerSession.open(ctx.applicationContext, emptyList(), key, dark)
        }
        if (!shown) Toast.makeText(ctx.applicationContext, "$heading · $sub", Toast.LENGTH_LONG).show()
    }
}
