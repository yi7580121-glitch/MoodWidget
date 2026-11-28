package com.moodnote.widget

import android.app.Activity
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * 完整 App 主界面：全屏 WebView 直接加载 assets 里的 v5.5 单文件网页。
 * 桌面小组件的空白处点击会打开这个 Activity；心情按钮仍然只发广播保存，不打开页面。
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true          // 页面内的图表、记录逻辑全部由 JS 驱动
            domStorageEnabled = true          // localStorage 持久化，file:// 下也需要开启
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100                    // 跟随系统字体大小容易导致布局错乱，固定缩放
        }

        // 页面内部跳转仍留在 WebView 中，不调用系统浏览器
        webView.webViewClient = WebViewClient()
        webView.loadUrl("file:///android_asset/index.html")
    }

    // 页面内没有多层导航，返回键直接退出即可；保留覆写以便后续扩展
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    // 兼容部分机型物理返回键
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
