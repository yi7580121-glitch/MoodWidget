package com.moodnote.widget

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * 完整 App 主界面：全屏 WebView 加载 assets/index.html（v5.5）。
 *
 * 数据同步（已修复 Ping-Pong 死循环）：
 *   1. 每次 onResume() 读取 SharedPreferences，用 evaluateJavascript 调用网页 window.updateFromNative(data)。
 *   2. 网页只合并数据并直接重绘，绝不 reload 页面（reload 会再次触发 onPageFinished -> 注入 -> 死循环）。
 *   3. 注入期间 isUpdatingFromNative = true，网页若在此窗口回写会被直接忽略，形成双保险。
 *   4. 网页保存日记时调用 JSBridge.onWebMoodSaved(date, mood)，原生写入 SharedPreferences 并刷新桌面卡片。
 */
class MainActivity : Activity() {

    private var webView: WebView? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    /** 原生正在向网页注入数据；此期间忽略网页回写，避免双向循环。 */
    @Volatile
    private var isUpdatingFromNative = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 页面底色 #F1EDE4，避免加载瞬间黑屏/白屏
        val pageBg = 0xFFF1EDE4.toInt()
        window.setBackgroundDrawable(ColorDrawable(pageBg))

        val root = FrameLayout(this)
        root.setBackgroundColor(pageBg)
        val wv = WebView(this)
        wv.setBackgroundColor(pageBg)
        root.addView(wv, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setContentView(root)
        webView = wv

        val settings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.textZoom = 100

        // 直接把 Activity 作为桥对象暴露给 JS，避免使用内部类 / 复杂签名
        wv.addJavascriptInterface(this, "JSBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // 页面刚加载完时推一次，保证 window.updateFromNative 已经存在
                pushToWeb()
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: WebChromeClient.FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback

                val intent = Intent(Intent.ACTION_GET_CONTENT)
                intent.addCategory(Intent.CATEGORY_OPENABLE)
                intent.type = "*/*"
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_FILE_CHOOSER)
                return true
            }
        }

        wv.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        // 每次进入 App（含从桌面卡片点开）都强制把原生最新数据塞给网页
        pushToWeb()
    }

    /** 原生 -> 网页：调用网页里的全局函数 window.updateFromNative(data)。 */
    private fun pushToWeb() {
        val wv = webView ?: return
        try {
            val json = MoodStorage.pendingRecordsJson(applicationContext)
            val script = "window.updateFromNative && window.updateFromNative(" + json + ");"

            // 打开注入窗口。网页端有 60ms 防抖 + 重绘，回调后延迟 400ms 再关闭窗口，
            // 确保整个注入过程里网页的回写都被忽略。
            isUpdatingFromNative = true
            wv.evaluateJavascript(script, object : ValueCallback<String> {
                override fun onReceiveValue(value: String?) {
                    wv.postDelayed({ isUpdatingFromNative = false }, 400)
                }
            })
        } catch (e: Exception) {
            isUpdatingFromNative = false
        }
    }

    /** 网页 -> 原生：网页保存日记后回调，回写本地存储并刷新桌面小组件。 */
    @JavascriptInterface
    fun onWebMoodSaved(date: String, mood: String) {
        // 原生正在注入数据时，网页的回写是注入引起的副作用，直接忽略，阻断循环
        if (isUpdatingFromNative) return
        try {
            MoodStorage.saveFromWeb(applicationContext, date, mood)
            MoodWidgetProvider.refreshAll(applicationContext)
        } catch (e: Exception) {
            // 忽略非法参数，避免网页脚本崩溃
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE_CHOOSER) return

        val callback = fileCallback ?: return
        fileCallback = null

        val list = ArrayList<Uri>()
        if (resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null) {
                var i = 0
                while (i < clip.itemCount) {
                    val item = clip.getItemAt(i)
                    if (item != null) list.add(item.uri)
                    i++
                }
            }
            val single = data.data
            if (single != null) list.add(single)
        }

        // 取消选择时必须回调 null，否则下一次点击文件选择会失效
        if (list.isEmpty()) callback.onReceiveValue(null)
        else callback.onReceiveValue(list.toTypedArray())
    }

    override fun onDestroy() {
        val callback = fileCallback
        if (callback != null) callback.onReceiveValue(null)
        fileCallback = null

        val wv = webView
        if (wv != null) wv.destroy()
        webView = null
        super.onDestroy()
    }

    companion object {
        private const val REQ_FILE_CHOOSER = 1001
    }
}
