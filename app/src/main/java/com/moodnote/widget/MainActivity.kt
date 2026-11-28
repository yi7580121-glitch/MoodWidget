package com.moodnote.widget

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 完整 App 主界面：全屏 WebView 加载 assets/index.html（v5.5）。
 *
 * 1. 双向数据桥：启动时把 SharedPreferences 的历史注入 localStorage；网页保存日记后回写原生并刷新桌面卡片。
 * 2. 文件选择：实现 onShowFileChooser，让网页里的头像/本地音乐 input 能拉起文件管理器与相册。
 * 3. 启动观感：窗口与 WebView 底色使用页面同色，避免加载瞬间黑屏/白屏。
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingConsumed = false

    /** 供网页调用：JSBridge.onWebMoodSaved(date, mood) / MoodNative.takePending()。 */
    inner class JsBridge {
        /** 网页保存日记后回写原生；同值忽略，避免注入引起的回写循环。 */
        @JavascriptInterface
        fun onWebMoodSaved(date: String, mood: String) {
            if (date != today()) return
            if (MoodStorage.todayMood(this@MainActivity) == mood) return
            runOnUiThread {
                MoodStorage.saveFromWeb(this@MainActivity, date, mood)
                MoodWidgetProvider.refreshAll(this@MainActivity)
            }
        }

        /** 原生 -> 网页：只在本次进程首次调用时返回待注入记录。 */
        @JavascriptInterface
        fun takePending(): String {
            if (pendingConsumed) return "[]"
            pendingConsumed = true
            return MoodStorage.pendingRecordsJson(this@MainActivity.applicationContext)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 页面外层背景是 #F1EDE4，统一底色避免加载瞬间出现黑/白闪屏
        val pageBg = Color.parseColor("#F1EDE4")
        window.setBackgroundDrawable(ColorDrawable(pageBg))
        val root = FrameLayout(this).apply { setBackgroundColor(pageBg) }
        webView = WebView(this).apply { setBackgroundColor(pageBg) }
        root.addView(
            webView,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setContentView(root)

        webView.settings.apply {
            javaScriptEnabled = true          // 记录、图表、导入逻辑全部由 JS 驱动
            domStorageEnabled = true          // localStorage 持久化，file:// 下也必须开启
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100                    // 固定字号，避免系统字体放大导致布局错乱
        }

        // 两个名字指向同一个桥对象：JSBridge 用于回写，MoodNative 用于启动时取待注入数据
        val bridge = JsBridge()
        webView.addJavascriptInterface(bridge, "JSBridge")
        webView.addJavascriptInterface(bridge, "MoodNative")

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val accept = fileChooserParams?.acceptTypes
                    ?.firstOrNull { it.isNotBlank() }
                    ?.takeIf { it.isNotBlank() }
                    ?: "*/*"
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = accept
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, fileChooserParams?.isMultiple ?: false)
                }
                startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_FILE_CHOOSER)
                return true
            }
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE_CHOOSER) return

        val callback = filePathCallback ?: return
        filePathCallback = null

        val uris = mutableListOf<Uri>()
        if (resultCode == RESULT_OK && data != null) {
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            }
            data.data?.let { uris.add(it) }
        }
        // 取消选择时必须回调 null，否则下一次点击文件选择会失效
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP &&
            webView.canGoBack()
        ) {
            webView.goBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        webView.destroy()
        super.onDestroy()
    }

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())

    companion object {
        private const val REQ_FILE_CHOOSER = 1001
    }
}
