package com.moodnote.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * 三个备选小组件的 AppWidgetProvider。
 *
 * 都放在同一个文件里，逻辑完全一致：
 *   - onUpdate：系统要求刷新（添加卡片、Launcher 重建、系统定时）时渲染
 *   - onReceive：跨天 / 改时间 / 换时区时重新渲染，保证日期与数据不残留
 */
class MinimalWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            WidgetSupport.update(context, appWidgetManager, id, WidgetSupport.KIND_MINIMAL)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (isClockChanged(intent.action)) WidgetSupport.refreshMinimal(context)
        super.onReceive(context, intent)
    }
}

class MemoryWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            WidgetSupport.update(context, appWidgetManager, id, WidgetSupport.KIND_MEMORY)
        }
    }

    /**
     * 用户拖动改尺寸（4x2 <-> 4x4）时立刻重绘。
     * 照片的边长是按「当前卡片宽高」算出来的正方形，不重绘就会停留在旧尺寸。
     */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        WidgetSupport.update(context, appWidgetManager, appWidgetId, WidgetSupport.KIND_MEMORY)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (isClockChanged(intent.action)) WidgetSupport.refreshMemory(context)
        super.onReceive(context, intent)
    }
}

class DashboardWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            WidgetSupport.update(context, appWidgetManager, id, WidgetSupport.KIND_DASHBOARD)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (isClockChanged(intent.action)) WidgetSupport.refreshDashboard(context)
        super.onReceive(context, intent)
    }
}

/** 日期 / 时间 / 时区变化时都要重绘，保证跨天后卡片上的日期与数据自动更新。 */
internal fun isClockChanged(action: String?): Boolean {
    return action == Intent.ACTION_DATE_CHANGED ||
        action == Intent.ACTION_TIME_CHANGED ||
        action == Intent.ACTION_TIMEZONE_CHANGED
}
