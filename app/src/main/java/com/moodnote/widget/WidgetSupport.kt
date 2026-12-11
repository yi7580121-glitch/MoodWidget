package com.moodnote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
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
 *   KIND_MEMORY    「回忆预览」 上半部分最新日记文字 + 右下角照片缩略图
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
            KIND_MEMORY -> bindMemory(context, views)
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

    /** 备选二：回忆预览。文字截断交给布局的 maxLines + ellipsize。 */
    private fun bindMemory(context: Context, views: RemoteViews) {
        val note = MoodStorage.lastNote(context).replace("\n", " ").trim()
        if (note.isEmpty()) {
            views.setTextViewText(R.id.memory_text, "还没有写下今天，点我记录 ✏️")
        } else {
            views.setTextViewText(R.id.memory_text, note)
        }
        views.setTextViewText(R.id.memory_date, formatMonthDay())

        val path = MoodStorage.lastThumbPath(context)
        var bitmap: android.graphics.Bitmap? = null
        if (path.isNotEmpty()) {
            try {
                bitmap = BitmapFactory.decodeFile(path)
            } catch (e: Exception) {
                bitmap = null
            }
        }
        if (bitmap != null) {
            views.setViewVisibility(R.id.memory_thumb, View.VISIBLE)
            views.setImageViewBitmap(R.id.memory_thumb, bitmap)
        } else {
            views.setViewVisibility(R.id.memory_thumb, View.GONE)
        }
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

    /** 点击卡片打开完整 App。 */
    private fun openApp(context: Context, widgetId: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getActivity(context, 9000 + widgetId, intent, flags)
    }
}
