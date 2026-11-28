package com.moodnote.widget

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 六种心情的定义，与网页版 index.html 中的 MOODS 一一对应。 */
object Moods {
    const val JOY = "joy"
    const val CALM = "calm"
    const val NEUTRAL = "neutral"
    const val ANXIOUS = "anxious"
    const val SAD = "sad"
    const val ANGRY = "angry"

    val ALL = listOf(JOY, CALM, NEUTRAL, ANXIOUS, SAD, ANGRY)

    fun label(key: String): String = when (key) {
        JOY -> "开心明朗"
        CALM -> "平静安稳"
        NEUTRAL -> "平淡一般"
        ANXIOUS -> "疲惫焦虑"
        SAD -> "低落难过"
        ANGRY -> "烦躁愤怒"
        else -> "未知"
    }

    fun emoji(key: String): String = when (key) {
        JOY -> "☀️"
        CALM -> "🌿"
        NEUTRAL -> "☁️"
        ANXIOUS -> "🌧️"
        SAD -> "🌊"
        ANGRY -> "🔥"
        else -> "·"
    }
}

/**
 * 本地数据存储。
 * SharedPreferences 默认只有本应用可读写，不需要网络权限，也不需要数据库。
 * 卸载应用会清除这些数据；如需备份，请自行导出（后续可扩展）。
 */
object MoodStorage {
    private const val PREF_NAME = "moodnote_widget_data"
    private const val KEY_LAST_DATE = "last_date"
    private const val KEY_LAST_MOOD = "last_mood"
    private const val KEY_LAST_TIME = "last_time"
    private const val KEY_TOTAL = "total_clicks"
    private const val KEY_HISTORY = "history"
    private const val MAX_HISTORY = 500

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())

    private fun nowTime(): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

    /** 点击心情按钮时调用：写入当天记录并保留最近 500 条历史。 */
    fun save(context: Context, mood: String) = saveAt(context, mood, todayKey())

    /**
     * 网页（WebView）保存日记后回写到原生。
     * 桌面卡片只展示今天，所以非今天的历史只进入 history，不覆盖卡片状态。
     */
    fun saveFromWeb(context: Context, date: String, mood: String) {
        if (mood !in Moods.ALL) return
        if (date == todayKey()) saveAt(context, mood, date) else appendHistory(context, date, mood)
    }

    private fun saveAt(context: Context, mood: String, date: String) {
        if (mood !in Moods.ALL) return

        val time = nowTime()
        val p = prefs(context)

        val history = HashSet(p.getStringSet(KEY_HISTORY, emptySet()) ?: emptySet())
        history.add("$date|$mood|$time")
        val trimmed = history.toSortedSet().toList().takeLast(MAX_HISTORY).toSet()

        p.edit()
            .putString(KEY_LAST_DATE, date)
            .putString(KEY_LAST_MOOD, mood)
            .putString(KEY_LAST_TIME, time)
            .putInt(KEY_TOTAL, p.getInt(KEY_TOTAL, 0) + 1)
            .putStringSet(KEY_HISTORY, trimmed)
            .apply()
    }

    private fun appendHistory(context: Context, date: String, mood: String) {
        val p = prefs(context)
        val history = HashSet(p.getStringSet(KEY_HISTORY, emptySet()) ?: emptySet())
        history.add("$date|$mood|${nowTime()}")
        p.edit()
            .putStringSet(KEY_HISTORY, history.toSortedSet().toList().takeLast(MAX_HISTORY).toSet())
            .apply()
    }

    /** 把原生历史记录导出成 JSON，供 App 启动时注入网页 localStorage。 */
    fun pendingRecordsJson(context: Context): String {
        val array = org.json.JSONArray()
        history(context).toSortedSet().forEach { item ->
            val parts = item.split("|")
            if (parts.size >= 3 && parts[1] in Moods.ALL) {
                array.put(
                    org.json.JSONObject()
                        .put("date", parts[0])
                        .put("mood", parts[1])
                        .put("time", parts[2])
                )
            }
        }
        return array.toString()
    }

    /** 今天是否已记录；返回心情 key 或 null。 */
    fun todayMood(context: Context): String? {
        val p = prefs(context)
        return if (p.getString(KEY_LAST_DATE, "") == todayKey()) {
            p.getString(KEY_LAST_MOOD, null)
        } else {
            null
        }
    }

    /** 卡片上的状态文字，给用户即时反馈，不依赖 Toast。 */
    fun statusText(context: Context): String {
        val mood = todayMood(context) ?: return "点一下心情按钮即可保存 · 不打开页面"
        val p = prefs(context)
        val time = p.getString(KEY_LAST_TIME, "") ?: ""
        return "今日已记录 ${time} · ${Moods.label(mood)} ${Moods.emoji(mood)}"
    }

    fun history(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_HISTORY, emptySet()) ?: emptySet()
}
