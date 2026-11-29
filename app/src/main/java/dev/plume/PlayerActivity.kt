package dev.plume

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * Full-screen live TV. Up and Down (or CH+ and CH−) change the channel, number keys jump to one, Left goes back to
 * the last channel, OK opens the channel list, Right shows what is on. Back closes the banner or the list, then the player.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    private lateinit var player: ExoPlayer
    private lateinit var surface: SurfaceView
    private lateinit var banner: LinearLayout
    private lateinit var status: TextView
    private lateinit var error: TextView
    private lateinit var list: ListView
    private lateinit var ink: LiveInk
    private val ui = Handler(Looper.getMainLooper())
    private var channels: List<IptvChannel> = emptyList()
    private var index = 0
    private var previous = -1
    private var typed = ""
    private val hideBanner = Runnable { banner.animate().alpha(0f).setDuration(200).start() }
    private val countWatched = Runnable { channels.getOrNull(index)?.let { IptvStore.watched(this, it.key) } }
    private val jump = Runnable { typed.toIntOrNull()?.let { tune(it - 1) }; typed = "" }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        channels = PlayerSession.channels
        if (channels.isEmpty()) return finish()
        index = PlayerSession.index.coerceIn(0, channels.lastIndex)
        ink = LiveInk(true) // video is watched in the dark
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this)
        root.addView(surface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        status = text("", 15f).apply { setPadding(dp(28), dp(24), dp(28), 0) }
        root.addView(status, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END))
        error = text("", 15f).apply {
            maxLines = 6
            visibility = View.GONE
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xE6000000.toInt()) }
        }
        root.addView(error, FrameLayout.LayoutParams(dp(520), WRAP_CONTENT, Gravity.CENTER))
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(48), dp(60), dp(48), dp(32))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0, 0xEB000000.toInt()))
        }
        root.addView(banner, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        list = ListView(this).apply {
            visibility = View.GONE
            divider = null
            dividerHeight = dp(4)
            setPadding(dp(24), dp(32), dp(24), dp(32))
            clipToPadding = false
            selector = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(ink.lit) }
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xF2000000.toInt(), 0x00000000))
            adapter = ChannelList()
            onItemClickListener = AdapterView.OnItemClickListener { _, _, i, _ -> closeList(); tune(i) }
        }
        root.addView(list, FrameLayout.LayoutParams(dp(460), MATCH_PARENT, Gravity.START))
        setContentView(root)

        player = ExoPlayer.Builder(this).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            setVideoSurfaceView(surface)
            playWhenReady = true
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    status.text = if (state == Player.STATE_BUFFERING) getString(R.string.live_tuning) else ""
                    if (state == Player.STATE_READY) error.visibility = View.GONE
                }

                override fun onPlayerError(e: PlaybackException) {
                    status.text = ""
                    error.text = getString(R.string.live_play_failed, e.errorCodeName)
                    error.visibility = View.VISIBLE
                }

                override fun onVideoSizeChanged(size: VideoSize) = fit(size)
            })
        }
        tune(index, remember = false)
    }

    override fun onStart() {
        super.onStart()
        // Live TV picks up at the live edge, not where it stopped.
        if (::player.isInitialized && player.mediaItemCount > 0) {
            player.seekToDefaultPosition()
            player.prepare()
            player.play()
        }
    }

    override fun onStop() {
        if (::player.isInitialized) player.stop()
        super.onStop()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }

    /** Letterboxed to the video's own shape. */
    private fun fit(size: VideoSize) {
        if (size.width == 0 || size.height == 0) return
        val root = surface.parent as View
        val ratio = size.width * size.pixelWidthHeightRatio / size.height
        val w = root.width
        val h = root.height
        if (w == 0 || h == 0) return
        val lp = surface.layoutParams
        if (w.toFloat() / h > ratio) { lp.height = h; lp.width = (h * ratio).toInt() } else { lp.width = w; lp.height = (w / ratio).toInt() }
        surface.layoutParams = lp
    }

    private fun tune(to: Int, remember: Boolean = true) {
        if (channels.isEmpty()) return
        val next = zap(to, 0, channels.size)
        if (remember && next != index) previous = index
        index = next
        val c = channels[index]
        error.visibility = View.GONE
        status.text = getString(R.string.live_tuning)
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setUserAgent(c.userAgent.ifBlank { IPTV_AGENT })
        if (c.referrer.isNotBlank()) http.setDefaultRequestProperties(mapOf("Referer" to c.referrer))
        val item = MediaItem.Builder().setUri(c.url).apply {
            val path = c.url.substringBefore('?').lowercase()
            if (path.endsWith(".m3u8") || "/hls/" in path) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        player.setMediaSource(DefaultMediaSourceFactory(http).createMediaSource(item))
        player.prepare()
        player.play()
        showBanner()
        // Only a channel watched for a few seconds counts as watched (Recent, last channel), not one zapped past.
        ui.removeCallbacks(countWatched)
        ui.postDelayed(countWatched, 5_000)
    }

    private fun showBanner() {
        val c = channels[index]
        banner.removeAllViews()
        val now = System.currentTimeMillis() / 1000
        val (current, next) = nowAndNext(IptvStore.guide[c.key].orEmpty(), now)
        banner.addView(text("${index + 1}", 30f).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(20) })
        banner.addView(ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; Logos.into(this, c.logo, dp(72)) },
            LinearLayout.LayoutParams(dp(72), dp(72)).apply { marginEnd = dp(20) })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(c.name, 24f).apply { typeface = try { resources.getFont(R.font.clock_serif) } catch (_: Exception) { Typeface.SERIF } })
        if (current != null) {
            texts.addView(text("${liveClock(this, current.start)}–${liveClock(this, current.stop)}  ${current.title}", 16f))
            texts.addView(View(this).apply {
                background = android.graphics.drawable.LayerDrawable(arrayOf(
                    GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(0x2EFFFFFF) },
                    android.graphics.drawable.ClipDrawable(GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(Color.WHITE) },
                        Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL).apply { level = (current.progress(now) * 10_000).toInt() },
                ))
            }, LinearLayout.LayoutParams(dp(420), dp(3)).apply { topMargin = dp(6); bottomMargin = dp(6) })
        } else if (c.groups.isNotEmpty()) texts.addView(text(c.groups.joinToString(" · "), 15f, ink.text2))
        if (next != null) texts.addView(text(getString(R.string.live_next, liveClock(this, next.start), next.title), 14f, ink.text2))
        banner.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        banner.addView(text(getString(R.string.live_keys), 13f, ink.text2))
        banner.animate().cancel()
        banner.alpha = 1f
        ui.removeCallbacks(hideBanner)
        ui.postDelayed(hideBanner, 5_000)
    }

    private fun openList() {
        list.visibility = View.VISIBLE
        (list.adapter as BaseAdapter).notifyDataSetChanged()
        list.setSelection(index)
        list.requestFocus()
        hideBanner.run()
    }

    private fun closeList() {
        list.visibility = View.GONE
        surface.requestFocus()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (list.visibility == View.VISIBLE || e.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(e)
        when (e.keyCode) {
            // Up and Down move through the list as it is drawn; CH+ goes to the next number, as on any TV.
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP -> tune(index - 1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_DOWN -> tune(index + 1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_LAST_CHANNEL -> if (previous >= 0) tune(previous)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE -> showBanner()
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> openList()
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                typed = (typed + (e.keyCode - KeyEvent.KEYCODE_0)).take(5)
                status.text = typed
                ui.removeCallbacks(jump)
                ui.postDelayed(jump, 1_500)
            }
            else -> return super.dispatchKeyEvent(e)
        }
        return true
    }

    /** Back closes the list, then hides the banner, then leaves. */
    // Plume doesn't opt in to predictive Back, so Android still calls this for the remote's Back key.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Plume's activities take Back here, as MainActivity does")
    override fun onBackPressed() {
        when {
            list.visibility == View.VISIBLE -> closeList()
            banner.alpha > 0f -> { ui.removeCallbacks(hideBanner); hideBanner.run(); banner.alpha = 0f }
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    private inner class ChannelList : BaseAdapter() {
        override fun getCount() = channels.size
        override fun getItem(i: Int) = channels[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convert: View?, parent: ViewGroup?): View {
            val row = convert as? LinearLayout ?: LinearLayout(this@PlayerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                addView(text("", 13f, ink.text2).apply { typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(dp(44), WRAP_CONTENT))
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, 0, 0)
                    addView(text("", 15f))
                    addView(text("", 12f, ink.text2))
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
            val c = channels[i]
            (row.getChildAt(0) as TextView).text = "${i + 1}"
            Logos.into(row.getChildAt(1) as ImageView, c.logo, dp(40))
            val texts = row.getChildAt(2) as LinearLayout
            (texts.getChildAt(0) as TextView).text = c.name
            (texts.getChildAt(1) as TextView).text = nowAndNext(IptvStore.guide[c.key].orEmpty(), System.currentTimeMillis() / 1000).first?.title.orEmpty()
            return row
        }
    }

    private fun text(s: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
}
