package dev.plume

import android.annotation.SuppressLint
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/** One widget on the home screen: Android's [id] for it, its background [opacity] (0–100 %) and its [size]. */
internal data class HomeWidget(val id: Int, val opacity: Int = WIDGET_OPACITY, val size: WidgetSize = WidgetSize.MEDIUM)

/** Heights in dp on the 960 × 540 dp TV canvas; the width follows the widget's own shape. */
internal enum class WidgetSize(val key: String, val height: Int) { SMALL("s", 96), MEDIUM("m", 132), LARGE("l", 176) }

internal const val WIDGET_OPACITY = 60
internal const val WIDGET_MAX = 4
internal val WIDGET_OPACITIES = (0..100 step 10).toList()

/** "12:60:m,15:0:l" → widgets, in order. Broken or repeated entries are dropped. */
internal fun parseWidgets(saved: String?): List<HomeWidget> = saved.orEmpty().split(',').mapNotNull { entry ->
    val parts = entry.trim().split(':')
    val id = parts.getOrNull(0)?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
    val opacity = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 100) ?: WIDGET_OPACITY
    val size = WidgetSize.entries.firstOrNull { it.key == parts.getOrNull(2) } ?: WidgetSize.MEDIUM
    HomeWidget(id, opacity, size)
}.distinctBy { it.id }.take(WIDGET_MAX)

internal fun formatWidgets(widgets: List<HomeWidget>) = widgets.joinToString(",") { "${it.id}:${it.opacity}:${it.size.key}" }

/** [id] one place to [dir] (-1 or 1); at either end it stays. */
internal fun moveWidget(widgets: List<HomeWidget>, id: Int, dir: Int): List<HomeWidget> {
    val from = widgets.indexOfFirst { it.id == id }
    val to = from + dir
    if (from < 0 || to !in widgets.indices) return widgets
    return widgets.toMutableList().apply { add(to, removeAt(from)) }
}

/** Width in dp for a widget [height] dp high: its own shape (min size), kept between a square and 2.6 × as wide. */
internal fun widgetWidth(minWidthDp: Int, minHeightDp: Int, height: Int): Int {
    val ratio = if (minWidthDp > 0 && minHeightDp > 0) minWidthDp.toFloat() / minHeightDp else 2f
    return (height * ratio.coerceIn(1f, 2.6f)).toInt()
}

/**
 * Real Android app widgets on the home screen: the host, and the views. The system keeps the widgets and their ids
 * across restarts; Plume only keeps which ids are on Home (pref "widgets"), with their look.
 */
internal class WidgetHost(private val ctx: Context) {
    val manager: AppWidgetManager? = if (ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_APP_WIDGETS))
        try { AppWidgetManager.getInstance(ctx) } catch (_: Exception) { null } else null
    val host: AppWidgetHost? = manager?.let { AppWidgetHost(ctx, HOST_ID) }
    val supported get() = manager != null

    fun providers(): List<AppWidgetProviderInfo> = try {
        manager?.installedProviders.orEmpty().sortedBy { label(it).lowercase() }
    } catch (_: Exception) { emptyList() }

    fun label(info: AppWidgetProviderInfo): String {
        val pm = ctx.packageManager
        val app = try { pm.getApplicationLabel(pm.getApplicationInfo(info.provider.packageName, 0)).toString() }
            catch (_: Exception) { info.provider.packageName }
        val name = try { info.loadLabel(pm) } catch (_: Exception) { null }
        return if (name.isNullOrBlank() || name == app) app else "$app · $name"
    }

    fun info(id: Int): AppWidgetProviderInfo? = try { manager?.getAppWidgetInfo(id) } catch (_: Exception) { null }

    fun allocate(): Int? = try { host?.allocateAppWidgetId() } catch (_: Exception) { null }

    fun bind(id: Int, info: AppWidgetProviderInfo) = try { manager?.bindAppWidgetIdIfAllowed(id, info.provider) == true } catch (_: Exception) { false }

    fun delete(id: Int) { try { host?.deleteAppWidgetId(id) } catch (_: Exception) {} }

    fun listen(on: Boolean) {
        try { if (on) host?.startListening() else host?.stopListening() } catch (_: Exception) {}
    }

    /**
     * The widget in a rounded card. The card is what takes focus: OK presses the widget's first button (most TV
     * widgets have one), and holding OK opens Plume's menu for it. [surface] is the theme's ground colour.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun card(w: HomeWidget, surface: Int, dp: (Int) -> Int): FrameLayout? {
        val info = info(w.id) ?: return null
        val view: AppWidgetHostView = try { host?.createView(ctx, w.id, info) } catch (_: Exception) { null } ?: return null
        val density = ctx.resources.displayMetrics.density
        val h = w.size.height
        val width = widgetWidth((info.minWidth / density).toInt(), (info.minHeight / density).toInt(), h).coerceAtMost(420)
        try {
            view.updateAppWidgetSize(Bundle(), width, h, width, h)
        } catch (_: Exception) {}
        view.setPadding(0, 0, 0, 0)
        return FrameLayout(ctx).apply {
            tag = w.id
            isFocusable = true
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            contentDescription = label(info)
            clipToOutline = true
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor((surface and 0xFFFFFF) or ((w.opacity * 255 / 100) shl 24))
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            layoutParams = ViewGroup.MarginLayoutParams(dp(width), dp(h))
            setOnClickListener { firstClickable(view)?.performClick() }
        }
    }

    private fun firstClickable(v: View): View? {
        if (v.hasOnClickListeners() && v.isEnabled) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstClickable(v.getChildAt(i))?.let { return it }
        return null
    }

    companion object {
        const val HOST_ID = 0x504C // "PL"
    }
}
