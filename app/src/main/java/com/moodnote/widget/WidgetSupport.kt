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
 * 只保留当天「最后一次追加 / 最新块」的文字用于桌面卡片显示。
 *
 * 网页把多次内容拼成：
 *   第一段文字
 *   🕒 15:34 追加
 *   补充内容
 *   🕒 18:20 追加
 *   最新内容
 * 这里从**最后一个**追加标记之后取文本；没有标记时原样返回。
 * 全角冒号、无空格、带 emoji / 方括号等变体一并处理。
 * 行首裸「追加：」也算标记，但句中出现「追加」二字不影响正常句子。
 */
internal fun latestDiarySegment(note: String): String {
    if (note.isEmpty()) return ""
    val text = note.replace("\r\n", "\n").replace('\r', '\n')
    var cut = -1

    // 1) 带时间戳的追加标记，取最后一个
    val timeAppend = Regex("""(?:🕒\s*|✏️\s*|\[)?\s*\d{1,2}[:：]\d{2}\s*追加\]?""")
    timeAppend.findAll(text).forEach { m ->
        cut = maxOf(cut, m.range.first + m.range.length)
    }

    // 2) 独立成行的裸「追加」标记（旧格式），同样取最后一个
    var offset = 0
    for (line in text.split('\n')) {
        val trimmed = line.trim()
        if (trimmed == "追加" || trimmed.startsWith("追加：") ||
            trimmed.startsWith("追加:") || trimmed.startsWith("追加 ") ||
            trimmed.startsWith("🕒 追加")
        ) {
            // 「追加：内容」的内容可能就在同一行，截到冒号后面而不是整行末尾
            val colon = line.indexOfAny(charArrayOf('：', ':'))
            val at = if (colon >= 0) offset + colon + 1 else offset + line.indexOf("追加") + 2
            cut = maxOf(cut, at)
        }
        offset += line.length + 1
    }

    val result = if (cut > 0 && cut <= text.length) text.substring(cut) else text
    return result.trim()
}

/**
 * 三个桌面小组件共用的渲染与刷新逻辑。
 *
 * 三种布局：
 *   KIND_MINIMAL   「极简留白」 左侧超大时间 + 右侧日期 + 左下角提示
 *   KIND_MEMORY    「回忆预览」 左半 2x2 文字（日期 + 最多 4 行正文、不省略）+ 右半 2x2 正方形照片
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
     *   左：日期 + 正文（不省略号，最多 4 行起，空间够就自动放宽），左对齐、垂直居中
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
        // 77手记 1.0：只展示当天最后一次追加 / 最新块的文字。
        // 段落内的换行合成空格：同样的行数里能塞进更多字，长句不容易被切。
        val note = latestDiarySegment(preview?.note.orEmpty())
            .replace("\r", "")
            .replace("\n", " ")
            .replace("\u3000", " ")
            .trim()
        val size = memorySize(context, manager, widgetId)
        val side = memorySidePx(context, size, note.length)

        if (preview == null) {
            views.setTextViewText(R.id.memory_date, formatMonthDay() + " · 还没有日记")
            views.setTextViewText(R.id.memory_text, "点我写下今天 ✏️")
            applyNoteTextStyle(context, views, size, side, "点我写下今天 ✏️")
        } else {
            views.setTextViewText(R.id.memory_date, memoryDateLine(preview))
            val text = when {
                note.isNotEmpty() -> note
                preview.hasImage -> "这一天，只留下一张照片"
                else -> "点我补一句今天 ✏️"
            }
            views.setTextViewText(R.id.memory_text, text)
            applyNoteTextStyle(context, views, size, side, text)
        }

        bindMemoryPhoto(context, views, side, preview?.thumbPath.orEmpty())
    }

    /**
     * 正文的字号 / 行数自适应。
     *
     * RemoteViews 不支持 AutoSizeTextView，所以这里用 StaticLayout 按卡片真实宽高试算：
     *   - 优先「整段文字完整放得下」的最大字号（短日记保持 13～15sp，读起来舒服）；
     *   - 放不下就一路缩到 10sp，取该字号能容纳的行数（最多 12 行），
     *     长诗句尽量多地显示出来；
     *   - 布局里 ellipsize="none"，所以任何情况下都不会出现「…」，
     *     用户把卡片拉到 4x4 后行数自动变多，诗句立刻完整。
     */
    private fun applyNoteTextStyle(
        context: Context,
        views: RemoteViews,
        size: WidgetSize,
        side: Int,
        text: String
    ) {
        val fit = fitNote(context, text, textWidthPx(context, size, side), textHeightPx(context, size))
        try {
            views.setTextViewTextSize(R.id.memory_text, android.util.TypedValue.COMPLEX_UNIT_SP, fit.sp)
            views.setInt(R.id.memory_text, "setMaxLines", fit.maxLines)
        } catch (e: Exception) {
        }
    }

    /** 左侧文字区的可用宽度：卡片宽度减去左右内边距、图文间距和照片边长。 */
    private fun textWidthPx(context: Context, size: WidgetSize, side: Int): Int {
        val padding = dp(context, 16f + 16f + 12f)
        return (size.widthPx - padding - side).coerceAtLeast(dp(context, 56f))
    }

    /** 左侧文字区的可用高度：卡片高度减去上下内边距与日期行。 */
    private fun textHeightPx(context: Context, size: WidgetSize): Int {
        val padding = dp(context, 12f + 12f)
        val dateLine = dp(context, 11f * 1.35f + 6f)   // 11sp 日期 + 6dp 间距
        return (size.heightPx - padding - dateLine).coerceAtLeast(dp(context, 24f))
    }

    /** 试算出的字号（sp）与行数上限。 */
    private data class TextFit(val sp: Float, val maxLines: Int)

    private fun fitNote(context: Context, text: String, widthPx: Int, heightPx: Int): TextFit {
        val defaultSp = 13f
        if (text.isEmpty() || widthPx <= 0 || heightPx <= 0) return TextFit(defaultSp, 4)

        var best: TextFit? = null
        var sp = 15f
        while (sp >= 10f) {
            val layout = buildNoteLayout(context, text, (sp * context.resources.displayMetrics.scaledDensity).toInt(), widthPx)
            if (layout == null || layout.lineCount <= 0) break

            if (layout.height <= heightPx) {
                // 整段放得下：用这个字号，行数就是实际行数
                return TextFit(sp, layout.lineCount.coerceIn(3, 12))
            }
            // 放不下：记录「这个字号最多能显示几行」，继续缩小以塞进更多字
            val lineHeight = (layout.height / layout.lineCount).coerceAtLeast(1)
            val lines = (heightPx / lineHeight).coerceIn(3, 12)
            best = TextFit(sp, lines)
            sp -= 0.5f
        }
        return best ?: TextFit(10f, 4)
    }

    private fun buildNoteLayout(
        context: Context,
        text: String,
        sizePx: Int,
        widthPx: Int
    ): android.text.StaticLayout? {
        return try {
            val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.textSize = sizePx.toFloat().coerceAtLeast(1f)
            paint.color = 0xFFF0EBE2.toInt()
            android.text.StaticLayout.Builder
                .obtain(text, 0, text.length, paint, widthPx)
                .setLineSpacing(dp(context, 2f).toFloat(), 1f)
                .setIncludePad(false)
                .setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE)
                .build()
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt()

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

    /** 卡片的实际尺寸（px），用来同时算照片边长和文字区宽高。 */
    private data class WidgetSize(val widthPx: Int, val heightPx: Int)

    private fun memorySize(context: Context, manager: AppWidgetManager, widgetId: Int): WidgetSize {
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
        val density = context.resources.displayMetrics.density
        return WidgetSize((widthDp * density).toInt(), (heightDp * density).toInt())
    }

    /**
     * 右侧照片的目标边长（像素）。
     *
     * 取「可用高度」与「卡片宽度的占比」中较小者。占比随正文长度自动收窄：
     * 短日记保持一半宽（照片更醒目），长诗句让出宽度给文字（每行能多放几个字），
     * 这样 4x2 也能把长句显示得更完整。上限 360px 是为了控制 RemoteViews
     * 跨进程传输体积（Binder 单次上限 1MB，360x360 ARGB 约 500KB，留足余量）。
     */
    private fun memorySidePx(context: Context, size: WidgetSize, noteLength: Int): Int {
        val density = context.resources.displayMetrics.density
        val widthDp = size.widthPx / density
        val heightDp = size.heightPx / density

        val share = when {
            noteLength > 140 -> 0.36f
            noteLength > 60 -> 0.42f
            else -> 0.48f
        }
        val byHeight = heightDp - 24f          // v19.0 卡片上下内边距各 12dp
        val byWidth = widthDp * share - 12f    // 右侧占 share，再让出 12dp 图文间距
        val sideDp = minOf(byHeight, byWidth).coerceIn(56f, 200f)
        val px = (sideDp * density).toInt()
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
