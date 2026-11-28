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

/**
 * 真正的 Android 桌面小组件。
 *
 * 点击按钮 -> 发一个广播给自己 -> 写入 SharedPreferences -> 刷新所有卡片文字。
 * 全程由 Launcher 桌面直接渲染 RemoteViews，不启动 Activity，不打开浏览器或任何页面。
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
        if (intent.action == ACTION_MOOD) {
            val mood = intent.getStringExtra(EXTRA_MOOD)
            if (mood != null && mood in Moods.ALL) {
                // 1. 立即本地保存
                MoodStorage.save(context, mood)

                // 2. 刷新桌面上所有本组件的实例（状态文字同步更新）
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, MoodWidgetProvider::class.java))
                for (id in ids) updateWidget(context, manager, id)

                // 3. 轻量反馈；即使系统限制后台 Toast，卡片文字也已经更新
                Toast.makeText(
                    context,
                    "已记录：${Moods.emoji(mood)} ${Moods.label(mood)}",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
        }
        // 其他系统广播（APPWIDGET_UPDATE / ENABLED / DISABLED 等）交给父类处理
        super.onReceive(context, intent)
    }

    private fun updateWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
        val views = RemoteViews(context.packageName, R.layout.mood_widget)
        views.setTextViewText(R.id.widget_status, MoodStorage.statusText(context))

        MOOD_BUTTONS.forEach { (viewId, mood) ->
            bindMoodClick(context, views, widgetId, viewId, mood)
        }

        manager.updateAppWidget(widgetId, views)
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

        // Android 12+ 要求 PendingIntent 显式声明可变性；不同按钮用不同 requestCode 避免互相覆盖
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

    companion object {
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
