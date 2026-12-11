package com.moodnote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 三个桌面小组件共用的渲染与刷新逻辑。
 *
 * 三种布局：
 *   KIND_MINIMAL   「极简留白」 左侧超大时间 + 右侧日期 + 左下角提示
 *   KIND_MEMORY    「回忆预览」 左半 2x2 文字（日期 + 两行正文）+ 右半 2x2 正方形照片
 *   KIND_DASHBOARD 「状态面板」 中间大字「已记录 X 天」+ 左下角信封 + 右下角加号
 *
 * 数据全部来自 SharedPreferences（由网页通过 JSBridge.onDiarySync 回写），
 * 每次刷新前都会做一次跨天校验，保证跨过 0 点后日期与数据自动更新。
 */
object WidgetSupport {

    const val KIND_MINIMAL = 0
    const val KIND_MEMORY = 1
    const val KIND_DASHBOARD = 2

    /** 刷新全部三种小组件。网页保存日记、跨天、开机后都调用这里。 */
    fun refreshAll(context: Context) {
        refreshMinimal(context)
        refreshMemory(context)
        refreshDashboard(context)
    }

    fun refreshMinimal(context: Context) {
        updateKind(context, MinimalWidgetProvider::class.java, KIND_MINIMAL)
    }

    fun refreshMemory(context: Context) {
        updateKind(context, MemoryWidgetProvider::class.java, KIND_MEMORY)
    }

    fun refreshDashboard(context: Context) {
        updateKind(context, DashboardWidgetProvider::class.java, KIND_DASHBOARD)
    }

    private fun updateKind(context: Context, cls: Class<*>, kind: Int) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, cls))
        for (id in ids) {
            update(context, manager, id, kind)
        }
    }

    /** 渲染单个小组件实例。 */
    fun update(context: Context, manager: AppWidgetManager, widgetId: Int, kind: Int) {
        // 跨天自愈：把过期的「今日快照」清掉，保证卡片上都是今天的数据
        try {
            MoodStorage.resetIfCrossDay(context)
        } catch (e: Exception) {
        }

        val layoutId = when (kind) {
            KIND_MINIMAL -> R.layout.widget_minimal
            KIND_MEMORY -> R.layout.widget_memory
            else -> R.layout.widget_dashboard
        }
        val views = RemoteViews(context.packageName, layoutId)

        when (kind) {
            KIND_MINIMAL -> bindMinimal(context, views)
            KIND_MEMORY -> bindMemory(context, views, manager, widgetId)
            else -> bindDashboard(context, views)
        }

        val rootId = when (kind) {
            KIND_MINIMAL -> R.id.widget_minimal_root
            KIND_MEMORY -> R.id.widget_memory_root
            else -> R.id.widget_dashboard_root
        }
        try {
            views.setOnClickPendingIntent(rootId, openApp(context, widgetId))
        } catch (e: Exception) {
        }

        manager.updateAppWidget(widgetId, views)
    }

    /** 备选一：极简留白。时间由布局里的 TextClock 自己走，这里只填日期。 */
    private fun bindMinimal(context: Context, views: RemoteViews) {
        views.setTextViewText(R.id.minimal_date, formatMonthDay())
        views.setTextViewText(R.id.minimal_week, formatWeekday())
    }

    /**
     * 备选二：回忆预览。
     *
     * 布局是左右各占一半（4x2 / 4x4 通用）：
     *   左：日期 + 正文（最多两行，超出省略），左对齐、垂直居中
     *   右：1:1 照片，centerCrop；这一条没有图就整块 GONE，只留极简灰色占位
     *
     * 图文取的是**同一条** DiaryPreview，不存在「12 号的字 + 11 号的图」。
     */
    private fun bindMemory(
        context: Context,
        views: RemoteViews,
        manager: AppWidgetManager,
        widgetId: Int
    ) {
        val preview = MoodStorage.latestPreview(context)
        val note = preview?.note
            ?.replace("\n", " ")
            ?.replace("\u3000", " ")
            ?.trim()
            .orEmpty()
        val side = memorySidePx(context, manager, widgetId)

        if (preview == null) {
            views.setTextViewText(R.id.memory_date, formatMonthDay() + " · 还没有日记")
            views.setTextViewText(R.id.memory_text, "点我写下今天 ✏️")
        } else {
            views.setTextViewText(R.id.memory_date, memoryDateLine(preview))
            val text = when {
                note.isNotEmpty() -> note
                preview.hasImage -> "这一天，只留下一张照片"
                else -> "点我补一句今天 ✏️"
            }
            views.setTextViewText(R.id.memory_text, text)
        }

        bindMemoryPhoto(context, views, side, preview?.thumbPath.orEmpty())
    }

    /** 照片：有图才 VISIBLE；没图整块 GONE，绝不能借用上一条记录的图。 */
    private fun bindMemoryPhoto(context: Context, views: RemoteViews, side: Int, path: String) {
        val bitmap = if (path.isEmpty()) null else squareThumb(context, path, side)

        if (bitmap == null) {
            views.setViewVisibility(R.id.memory_thumb, View.GONE)
            // 占位方块的尺寸跟照片一致，避免「有图 / 没图」时布局跳动
            views.setInt(R.id.memory_thumb_ph, "setMinimumWidth", side)
            views.setInt(R.id.memory_thumb_ph, "setMinimumHeight", side)
            views.setViewVisibility(R.id.memory_thumb_ph, View.VISIBLE)
        } else {
            views.setImageViewBitmap(R.id.memory_thumb, bitmap)
            views.setViewVisibility(R.id.memory_thumb, View.VISIBLE)
            views.setViewVisibility(R.id.memory_thumb_ph, View.GONE)
        }
    }

    /**
     * 把缩略图裁成 1:1 正方形（居中裁切）并按目标边长缩放，最后切 14dp 圆角。
     *
     * 为什么要自己裁：RemoteViews 里只有 LinearLayout / FrameLayout 这些基础容器，
     * 做不出「正方形且不拉伸」的约束，所以直接给一张方图，ImageView 用 wrap_content
     * 就是精确的正方形，任何屏幕密度、任何小组件尺寸都不会变形。
     */
    private fun squareThumb(context: Context, path: String, side: Int): android.graphics.Bitmap? {
        if (side <= 0) return null
        return try {
            val bounds = android.graphics.BitmapFactory.Options()
            bounds.inJustDecodeBounds = true
            android.graphics.BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= side && bounds.outHeight / (sample * 2) >= side) {
                sample *= 2
            }
            val options = android.graphics.BitmapFactory.Options()
            options.inSampleSize = sample

            val source = android.graphics.BitmapFactory.decodeFile(path, options) ?: return null
            val edge = minOf(source.width, source.height)
            if (edge <= 0) {
                source.recycle()
                return null
            }
            val cropped = if (source.width == source.height) {
                source
            } else {
                android.graphics.Bitmap.createBitmap(
                    source,
                    (source.width - edge) / 2,
                    (source.height - edge) / 2,
                    edge,
                    edge
                )
            }
            val scaled = if (cropped.width == side) {
                cropped
            } else {
                android.graphics.Bitmap.createScaledBitmap(cropped, side, side, true)
            }

            val radius = minOf(14f * context.resources.displayMetrics.density, side / 2f)
            val output = android.graphics.Bitmap.createBitmap(side, side, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(output)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.shader = android.graphics.BitmapShader(
                scaled,
                android.graphics.Shader.TileMode.CLAMP,
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(
                android.graphics.RectF(0f, 0f, side.toFloat(), side.toFloat()),
                radius,
                radius,
                paint
            )

            if (scaled !== cropped) scaled.recycle()
            if (cropped !== source) cropped.recycle()
            source.recycle()
            output
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /**
     * 右侧照片的目标边长（像素）。
     *
     * 取「可用高度」与「卡片宽度的 48%」中较小者：4x2 时受高度限制，4x4 时受宽度限制，
     * 两种尺寸下都不会把左边的文字挤没，也不会把图片拉成长方形。
     * 上限 360px 是为了控制 RemoteViews 跨进程传输体积（Binder 单次上限 1MB，
     * 360x360 的 ARGB 位图约 500KB，留足余量）。
     */
    private fun memorySidePx(context: Context, manager: AppWidgetManager, widgetId: Int): Int {
        var widthDp = 250f
        var heightDp = 110f
        try {
            val options = manager.getAppWidgetOptions(widgetId)
            val w = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
            val h = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
            if (w > 0) widthDp = w.toFloat()
            if (h > 0) heightDp = h.toFloat()
        } catch (e: Exception) {
        }

        val byHeight = heightDp - 28f          // 卡片上下内边距各 14dp
        val byWidth = widthDp * 0.48f - 12f    // 右侧占一半，再让出 12dp 图文间距
        val sideDp = minOf(byHeight, byWidth).coerceIn(56f, 200f)
        val px = (sideDp * context.resources.displayMetrics.density).toInt()
        return px.coerceIn(120, 360)
    }

    /** 日期行：心情 emoji + 月日 + 今天 / 昨天。 */
    private fun memoryDateLine(preview: DiaryPreview): String {
        val date = preview.date
        val label = formatRecordDate(date)
        val emoji = if (preview.mood.isNotEmpty()) Moods.emoji(preview.mood) + " " else ""
        return emoji + label
    }

    /** 把 yyyy-MM-dd 转成「12月12日 · 今天」。 */
    fun formatRecordDate(date: String): String {
        val text = try {
            val parser = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val target = parser.parse(date)
            if (target == null) {
                ""
            } else {
                val out = SimpleDateFormat("M月d日", Locale.CHINA).format(target)
                val days = dayDiff(target)
                when (days) {
                    0L -> out + " · 今天"
                    1L -> out + " · 昨天"
                    else -> out
                }
            }
        } catch (e: Exception) {
            ""
        }
        return if (text.isEmpty()) formatMonthDay() else text
    }

    /** 目标日期与今天相差几天（0 = 今天，1 = 昨天）。 */
    private fun dayDiff(target: Date): Long {
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        val startOfToday = cal.timeInMillis

        cal.time = target
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        val startOfTarget = cal.timeInMillis

        return (startOfToday - startOfTarget) / (24L * 60L * 60L * 1000L)
    }

    /** 备选三：状态面板。 */
    private fun bindDashboard(context: Context, views: RemoteViews) {
        val days = MoodStorage.recordedDays(context)
        views.setTextViewText(R.id.dashboard_days, "已记录 " + days + " 天")
        val record = MoodStorage.todayRecord(context)
        if (record == null) {
            views.setTextViewText(R.id.dashboard_hint, "今天还没记录")
        } else {
            views.setTextViewText(R.id.dashboard_hint, "今天已记录 " + record.time)
        }
    }

    fun formatMonthDay(): String =
        SimpleDateFormat("M月d日", Locale.CHINA).format(Date())

    fun formatWeekday(): String =
        SimpleDateFormat("EEEE", Locale.CHINA).format(Date())

    /**
     * 点击卡片打开完整 App。
     *
     * CLEAR_TOP + SINGLE_TOP 的组合：Activity 已经在栈里时直接复用它并回调 onNewIntent，
     * 不会走 onCreate → 不会重建 WebView → 网页里正在播放的音乐不会被打断。
     * 少了 SINGLE_TOP，CLEAR_TOP 会把旧实例 finish 掉再新建一个，音乐立刻中断。
     */
    private fun openApp(context: Context, widgetId: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getActivity(context, 9000 + widgetId, intent, flags)
    }
}
