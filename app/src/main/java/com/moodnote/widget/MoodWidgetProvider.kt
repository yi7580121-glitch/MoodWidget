package com.moodnote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 桌面小组件（v5.5 卡片风格）。
 *
 * - 点 6 个心情按钮：发广播给自己 -> 写 SharedPreferences -> 刷新所有卡片，不打开任何页面。
 * - 点卡片空白处：打开 MainActivity（全屏 WebView，加载 assets/index.html）。
 * - 卡片由 Launcher 直接用 RemoteViews 渲染，顶部渐变会随今日心情切换。
 */
class MoodWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            updateWidget(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action

        // 日期 / 时间 / 时区变化时刷新卡片，保证右上角日期跨天后仍然正确
        if (action == Intent.ACTION_DATE_CHANGED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED
        ) {
            refreshAll(context)
            return
        }

        if (action == ACTION_MOOD) {
            val mood = intent.getStringExtra(EXTRA_MOOD)
            if (mood != null && mood in Moods.ALL) {
                MoodStorage.save(context, mood)

                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, MoodWidgetProvider::class.java))
                for (id in ids) updateWidget(context, manager, id)

                Toast.makeText(
                    context,
                    "已记录：${Moods.emoji(mood)} ${Moods.label(mood)}",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
        }
        super.onReceive(context, intent)
    }

    companion object {

        /** 网页保存日记后由 MainActivity 调用，刷新桌面上所有卡片实例。 */
        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, MoodWidgetProvider::class.java))
            for (id in ids) updateWidget(context, manager, id)
        }

        fun updateWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.mood_widget)

            // 顶部：今日心情大图标 / 标题 / 状态文字 / 渐变背景
            val todayMood = MoodStorage.todayMood(context)
            views.setTextViewText(
                R.id.widget_big_emoji,
                if (todayMood == null) "🌿" else Moods.emoji(todayMood)
            )
            views.setTextViewText(
                R.id.widget_mood_title,
                if (todayMood == null) "心语 · 今天心情" else Moods.label(todayMood)
            )
            views.setTextViewText(R.id.widget_status, MoodStorage.statusText(context))
            // 右上角日期：取系统当前时间格式化为 MM月dd日（如 12月06日）
            views.setTextViewText(R.id.widget_date, formatToday())
            views.setInt(R.id.widget_top, "setBackgroundResource", topBackground(todayMood))

            // 空白区域：点击打开完整 App
            val openApp = openAppPendingIntent(context, widgetId)
            views.setOnClickPendingIntent(R.id.widget_root, openApp)
            views.setOnClickPendingIntent(R.id.widget_top, openApp)
            views.setOnClickPendingIntent(R.id.widget_bottom, openApp)

            // 心情按钮：点击只保存，不打开页面
            MOOD_BUTTONS.forEach { (viewId, mood) ->
                bindMoodClick(context, views, widgetId, viewId, mood)
            }

            manager.updateAppWidget(widgetId, views)
        }

        /** 右上角日期文案：系统当前时间 -> 「MM月dd日」，例如 12月06日。 */
        private fun formatToday(): String {
            val formatter = SimpleDateFormat("MM'月'dd'日'", Locale.CHINA)
            return formatter.format(Date())
        }

        /** 顶部渐变背景，与网页版 .widget-top[data-mood="..."] 一一对应。 */
        private fun topBackground(mood: String?): Int = when (mood) {
            Moods.JOY -> R.drawable.widget_top_joy
            Moods.CALM -> R.drawable.widget_top_calm
            Moods.NEUTRAL -> R.drawable.widget_top_neutral
            Moods.ANXIOUS -> R.drawable.widget_top_anxious
            Moods.SAD -> R.drawable.widget_top_sad
            Moods.ANGRY -> R.drawable.widget_top_angry
            else -> R.drawable.widget_top_default
        }

        private fun bindMoodClick(
            context: Context,
            views: RemoteViews,
            widgetId: Int,
            buttonId: Int,
            mood: String
        ) {
            val intent = Intent(context, MoodWidgetProvider::class.java).apply {
                action = ACTION_MOOD
                putExtra(EXTRA_MOOD, mood)
                putExtra(EXTRA_WIDGET_ID, widgetId)
            }

            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                widgetId * 100 + Moods.ALL.indexOf(mood),
                intent,
                flags
            )
            views.setOnClickPendingIntent(buttonId, pendingIntent)
        }

        /** 点击卡片空白处进入 MainActivity。 */
        private fun openAppPendingIntent(context: Context, widgetId: Int): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            return PendingIntent.getActivity(context, 8000 + widgetId, intent, flags)
        }

        const val ACTION_MOOD = "com.moodnote.widget.ACTION_MOOD"
        const val EXTRA_MOOD = "mood"
        const val EXTRA_WIDGET_ID = "appWidgetId"

        val MOOD_BUTTONS = listOf(
            R.id.btn_joy to Moods.JOY,
            R.id.btn_calm to Moods.CALM,
            R.id.btn_neutral to Moods.NEUTRAL,
            R.id.btn_anxious to Moods.ANXIOUS,
            R.id.btn_sad to Moods.SAD,
            R.id.btn_angry to Moods.ANGRY
        )
    }
}
