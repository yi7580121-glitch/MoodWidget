package com.moodnote.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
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
    private const val KEY_LAST_NOTE = "last_note"
    private const val KEY_LAST_THUMB = "last_thumb"
    private const val MAX_HISTORY = 500

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /** 当前系统日期 yyyy-MM-dd。跨天校验的唯一基准。 */
    fun todayKey(): String =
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

    /** 一次性读取「昨日快照」用到的日期——跨天校验基准。 */
    fun lastRecordDate(context: Context): String {
        val p = prefs(context)
        return p.getString(KEY_LAST_DATE, "") ?: ""
    }

    /**
     * 今天真正有效的一条记录。
     *
     * 关键点：判定「今天有没有打卡」只看 history 里是否存在 date == 今天 的条目，
     * 而不是只看 last_date 快照。因为 last_date / last_mood / last_time 这三项
     * 可能被网页回写（JSBridge.onWebMoodSaved）单独改掉，出现「日期是今天、
     * 心情和时间却是昨天」的不一致状态——这正是跨天后卡片不重置的根因。
     *
     * @return 今天的最新一条记录；今天没有记录时返回 null。
     */
    fun todayRecord(context: Context): TodayRecord? {
        val today = todayKey()
        var mood = ""
        var time = ""

        history(context).forEach { item ->
            val parts = item.split("|")
            if (parts.size >= 3 && parts[0] == today && parts[1] in Moods.ALL) {
                // 同一天可能有多条（HH:mm 字典序即时间序），只取最晚的一条
                if (mood.isEmpty() || parts[2] >= time) {
                    mood = parts[1]
                    time = parts[2]
                }
            }
        }

        if (mood.isEmpty()) return null
        return TodayRecord(mood, time)
    }

    /**
     * 跨天自愈：lastRecordDate 与系统今天不一致（或与 history 冲突）时，
     * 清掉过期的「今日快照」，让卡片强制回到「未打卡」。
     * history 与累计次数保持不动，历史记录不会丢。
     *
     * @return true 表示确实检测到跨天并做了重置。
     */
    fun resetIfCrossDay(context: Context): Boolean {
        val p = prefs(context)
        val lastDate = p.getString(KEY_LAST_DATE, "") ?: ""
        if (lastDate.isEmpty()) return false

        val today = todayKey()
        // 日期是今天、且 history 里确实有今天的记录 -> 数据一致，不动
        if (lastDate == today && todayRecord(context) != null) return false

        p.edit()
            .remove(KEY_LAST_DATE)
            .remove(KEY_LAST_MOOD)
            .remove(KEY_LAST_TIME)
            .apply()
        return true
    }

    /** 今天是否已记录；返回心情 key 或 null。 */
    fun todayMood(context: Context): String? = todayRecord(context)?.mood

    /** 卡片上的状态文字，给用户即时反馈，不依赖 Toast。 */
    fun statusText(context: Context): String {
        val record = todayRecord(context) ?: return "点下方图标记录今天"
        return "今日已记录 ${record.time} · ${Moods.label(record.mood)} ${Moods.emoji(record.mood)}"
    }

    fun history(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_HISTORY, emptySet()) ?: emptySet()

    // ===== 以下是给桌面小组件用的「最新日记」缓存 =====

    /**
     * 网页保存日记后回写：历史记录 + 最新一条的文字与缩略图。
     * 缩略图在网页端已经缩到 200px，这里再存成 jpg，避免大图占内存与跨进程传输超限。
     */
    fun saveDiaryPreview(context: Context, date: String, mood: String, note: String, imageDataUrl: String) {
        if (mood.isNotEmpty()) {
            saveFromWeb(context, date, mood)
        }
        val p = prefs(context)
        val editor = p.edit()
        if (note.isNotEmpty()) editor.putString(KEY_LAST_NOTE, note)
        val thumb = saveThumb(context, imageDataUrl)
        if (thumb.isNotEmpty()) editor.putString(KEY_LAST_THUMB, thumb)
        editor.apply()
    }

    /** 最新一条日记的文字（可能为空）。 */
    fun lastNote(context: Context): String = prefs(context).getString(KEY_LAST_NOTE, "") ?: ""

    /** 缩略图的本地文件路径；不存在时返回空字符串。 */
    fun lastThumbPath(context: Context): String {
        val path = prefs(context).getString(KEY_LAST_THUMB, "") ?: ""
        if (path.isEmpty()) return ""
        val file = File(path)
        return if (file.exists() && file.length() > 0) path else ""
    }

    /** 历史里出现过记录的天数（按日期去重），用于「已记录 X 天」。 */
    fun recordedDays(context: Context): Int {
        val dates = HashSet<String>()
        history(context).forEach { item ->
            val parts = item.split("|")
            if (parts.size >= 3 && parts[0].isNotEmpty()) dates.add(parts[0])
        }
        return dates.size
    }

    /** 把网页传来的 dataURL 缩成小 jpg 存进应用私有目录。 */
    private fun saveThumb(context: Context, dataUrl: String): String {
        if (dataUrl.length < 64) return ""
        val idx = dataUrl.indexOf("base64,")
        if (idx < 0) return ""

        return try {
            val bytes = Base64.decode(dataUrl.substring(idx + 7), Base64.DEFAULT)
            val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return ""
            val max = 220
            val scale = minOf(max.toFloat() / source.width, max.toFloat() / source.height, 1f)
            val width = (source.width * scale).toInt().coerceAtLeast(1)
            val height = (source.height * scale).toInt().coerceAtLeast(1)
            val small = Bitmap.createScaledBitmap(source, width, height, true)

            val file = File(context.filesDir, "widget_thumb.jpg")
            val out = FileOutputStream(file)
            small.compress(Bitmap.CompressFormat.JPEG, 82, out)
            out.close()

            if (small !== source) small.recycle()
            source.recycle()
            file.absolutePath
        } catch (e: Exception) {
            ""
        }
    }
}

/** 今天的一条心情记录（mood 为心情 key，time 为 HH:mm）。 */
data class TodayRecord(val mood: String, val time: String)
