package com.moodnote.widget

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private var rootView: FrameLayout? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    /** 键盘高度监听：上一次上报值，避免同一个高度反复通知网页。 */
    private var lastKeyboardDp = -1
    private var lastVisibleDp = -1
    private var keyboardLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    /** 锁屏 / 通知栏媒体控制。 */
    private var nowPlaying: NowPlaying? = null

    /** 原生正在向网页注入数据；此期间忽略网页回写，避免双向循环。 */
    @Volatile
    private var isUpdatingFromNative = false

    /** 页面还没加载完时收到的媒体指令，等 onPageFinished 后补发，避免锁屏按键「点了个寂寞」。 */
    private val pendingWebActions = ArrayList<String>()
    @Volatile
    private var pageReady = false

    /** Android 13+ 通知权限只主动申请一次，避免每次状态同步都弹窗。 */
    private var notificationPermissionAsked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 77手记 1.1 键盘修复：adjustPan 让键盘弹起时整体上移 WebView，
        // 网页高度不被压缩、底部导航不会被顶到键盘上方；真实 IME 高度由
        // installKeyboardHeightReporter 推给网页，网页据此重排弹窗和输入框。
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 明确让 decor 适配系统窗口（含 IME insets），绝不能全屏铺满忽略键盘。
            window.setDecorFitsSystemWindows(true)
        }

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
        rootView = root

        // WindowInsets 透传：不消费 IME insets，交给系统按 adjustPan 平移整个窗口。
        // 某些机型上如果这里 return CONSUMED，WebView 会保持全屏高度并被键盘盖住。
        root.setOnApplyWindowInsetsListener { _, insets -> insets }

        // 键盘高度变化时把 IME 高度 / 可视区域高度传给网页，触发弹窗和底栏重排。
        installKeyboardHeightReporter(root)

        // 硬件加速：新版页面大量使用 backdrop-filter 毛玻璃与弹簧动画，
        // 走软件层会明显掉帧，这里把合成交给 GPU。
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        // 系统媒体控制（锁屏 / 通知栏 / 控制中心）
        setupNowPlaying()
        // Android 13+ 的媒体通知必须有通知权限，启动时先要下来，
        // 否则等用户切到后台播歌时再申请，弹窗会被系统丢弃，通知永远不出现。
        requestNotificationPermissionIfNeeded()

        val settings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.textZoom = 100
        // 统一走系统无衬线字体：部分机型默认 serif 缺少颜文字 / 特殊符号字形，会显示成豆腐块。
        settings.standardFontFamily = "sans-serif"
        settings.sansSerifFontFamily = "sans-serif"
        settings.fixedFontFamily = "monospace"
        // 本地音乐、照片都存在 IndexedDB，日记正文在 localStorage。
        // file:// 页面要读到这些存储，必须放开本地文件访问，否则覆盖安装后
        // 会出现「音乐列表空了 / 图片全丢了」的错觉（其实是读不到库）。
        settings.allowFileAccessFromFileURLs = true
        settings.allowUniversalAccessFromFileURLs = true
        // 允许无手势自动续播：回到前台恢复上次播放的音乐时，不会因为
        // 没有用户点击而被 WebView 静默拦截。
        settings.mediaPlaybackRequiresUserGesture = false

        // 强制不吃缓存：覆盖安装后必须立刻用上 APK 里最新的 assets/index.html，
        // 否则 WebView 可能沿用上一次加载的旧页面，表现为「装了新包却毫无变化」。
        // 注意：只清 HTTP 缓存与前进后退栈，绝不动 localStorage（那是用户的心情数据）。
        wv.clearCache(true)
        wv.clearHistory()

        // 直接把 Activity 作为桥对象暴露给 JS，避免使用内部类 / 复杂签名
        wv.addJavascriptInterface(this, "JSBridge")
        // 网页里导出备份 / 日记使用的是 AndroidBridge.saveToDownloads，
        // 这里必须另外注册一个同名对象，否则导出会静默失败（WebView 不支持 a[download]）。
        wv.addJavascriptInterface(this, "AndroidBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                // 页面刚加载完时推一次，保证 window.updateFromNative 已经存在
                pushToWeb()
                val pending = synchronized(pendingWebActions) {
                    val copy = pendingWebActions.toList()
                    pendingWebActions.clear()
                    copy
                }
                pending.forEach { sendToWeb(it) }
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: WebChromeClient.FileChooserParams
            ): Boolean {
                // 取消上一次未结束的选择，否则下一次点击会失效
                fileCallback?.onReceiveValue(null)
                fileCallback = callback

                val accepts = params.acceptTypes?.toList().orEmpty()
                val wantsImage = accepts.any {
                    it.equals("image/*", ignoreCase = true) || it.startsWith("image/", ignoreCase = true)
                }
                val wantsAudio = accepts.any {
                    it.equals("audio/*", ignoreCase = true) || it.startsWith("audio/", ignoreCase = true)
                }
                val wantsText = accepts.any {
                    it.contains("json", ignoreCase = true) || it.startsWith("text/", ignoreCase = true)
                }

                var intent: Intent
                if (wantsImage) {
                    // 图片：直接进系统相册，缩略图可见，支持多选，不再跳文件管理器
                    intent = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    if (intent.resolveActivity(packageManager) == null) {
                        intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                } else {
                    // v1.4：音频与 JSON 备份使用「完全相同」的 SAF 安全访问选择器。
                    // 关键：type 必须是 */*，不能写 audio/*。
                    // 小米/HyperOS 上 ACTION_OPEN_DOCUMENT + type="audio/*" 会被系统
                    // 解析到「下载内容」那个只列文件夹的页面；而备份用的 type="*/*"
                    // 才会进入「最近 / 浏览 / 我的手机」的完整 SAF 页面。
                    // 音频类型过滤交给 EXTRA_MIME_TYPES，既保留 audio/* 的过滤语义，
                    // 又和导入备份走同一个系统页面。绝不设 EXTRA_INITIAL_URI。
                    val multiSelect = try {
                        @Suppress("DEPRECATION")
                        params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
                    } catch (e: Exception) {
                        false
                    }
                    val mimeTypes = when {
                        wantsAudio -> arrayOf(
                            "audio/*",          // 兜底：所有音频
                            "audio/mpeg",       // mp3
                            "audio/mp4",        // m4a / mp4
                            "audio/wav",
                            "audio/x-wav",
                            "audio/ogg",
                            "audio/flac"
                        )
                        wantsText -> arrayOf(
                            "application/json", "text/json", "text/plain", "*/*"
                        )
                        else -> arrayOf("*/*")
                    }
                    intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"   // 与导入备份一致，保证进入完整 SAF 浏览页
                        putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
                        // 音乐必须多选；其他入口按网页 input 的 multiple 决定
                        if (wantsAudio || multiSelect) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        if (wantsAudio) addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                    // 仅音乐入口：优先锁定系统文档浏览器（SAF），
                    // 避免 ROM 把 audio 路由到「下载内容」那个文件夹列表页。
                    // 导入备份的 intent 保持原样不动。
                    if (wantsAudio) {
                        try {
                            val resolved = packageManager.queryIntentActivities(intent, 0)
                            val saf = resolved.firstOrNull {
                                it.activityInfo.packageName.contains("documentsui", ignoreCase = true)
                            } ?: resolved.firstOrNull {
                                it.activityInfo.packageName.contains("filemanager", ignoreCase = true)
                            }
                            if (saf != null) intent.setPackage(saf.activityInfo.packageName)
                        } catch (e: Exception) {
                            // 解析失败就交给系统默认 SAF handler
                        }
                    }
                    if (intent.resolveActivity(packageManager) == null) {
                        intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
                            if (wantsAudio || multiSelect) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        }
                    }
                }

                return try {
                    // 音频 / JSON 直接进系统文档浏览器，不再套 createChooser，
                    // 否则小米会展示一屏“下载内容”应用列表而不是完整浏览页
                    val title = if (wantsImage) "选择图片" else "选择文件"
                    if (wantsImage) {
                        startActivityForResult(Intent.createChooser(intent, title), REQ_FILE_CHOOSER)
                    } else {
                        startActivityForResult(intent, REQ_FILE_CHOOSER)
                    }
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    callback.onReceiveValue(null)
                    false
                }
            }
        }

        wv.loadUrl("file:///android_asset/index.html")

        // Android 9 及以下写相册需要运行时授权，否则保存海报会失败（Android 10+ 不需要）
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            try {
                requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
            } catch (e: Exception) {
                // 忽略：用户拒绝时保存海报会提示失败，不影响其它功能
            }
        }
    }

    /**
     * 监听真实可见区域高度，算出 IME 高度并通过 JSBridge 通知网页。
     *
     * adjustPan 下 WebView 高度不变、visualViewport 读不到键盘，所以原生实测
     * 可见区域变化算一次 IME 高度推过去，网页以原生值为准重排弹窗与底栏。
     */
    private fun installKeyboardHeightReporter(root: FrameLayout) {
        val frame = Rect()
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            try {
                root.getWindowVisibleDisplayFrame(frame)
                val fullHeight = root.rootView?.height?.takeIf { it > 0 } ?: root.height
                val density = resources.displayMetrics.density.coerceAtLeast(0.01f)
                val rawPx = fullHeight - frame.bottom
                // 小于 80dp 的差值通常是状态栏 / 装饰高度，不算键盘
                val kbPx = if (rawPx > 80f * density) rawPx else 0
                val kbDp = (kbPx / density).toInt()
                val visibleDp = (frame.height() / density).toInt()
                if (kbDp != lastKeyboardDp || visibleDp != lastVisibleDp) {
                    lastKeyboardDp = kbDp
                    lastVisibleDp = visibleDp
                    sendToWeb(
                        "window.__moodnoteSetKeyboardHeight && " +
                            "window.__moodnoteSetKeyboardHeight($kbDp,$visibleDp);"
                    )
                }
            } catch (e: Exception) {
            }
        }
        keyboardLayoutListener = listener
        root.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    override fun onResume() {
        super.onResume()
        // 每次进入 App（含从桌面卡片点开）都强制把原生最新数据塞给网页
        pushToWeb()
        // 从系统设置里打开通知权限后回到 App，补发一次媒体通知
        nowPlaying?.refresh()
    }

    /**
     * 从桌面小组件点进来时复用当前实例（launchMode=singleTop + FLAG_ACTIVITY_SINGLE_TOP）。
     *
     * 这里刻意什么都不做：WebView 不重建、页面不 reload，
     * 网页里正在播放的音乐与播放进度都不会被打断。
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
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
            WidgetSupport.refreshAll(applicationContext)
        } catch (e: Exception) {
            // 忽略非法参数，避免网页脚本崩溃
        }
    }

    /**
     * 网页 -> 原生：同步「最新一条日记」给桌面小组件。
     *
     * @param date         日记日期 yyyy-MM-dd
     * @param mood         心情 key（joy/calm/...，可为空）
     * @param note         日记正文（网页已截断到 200 字）
     * @param imageDataUrl 第一张配图缩略图的 dataURL（无图时为空字符串）
     */
    @JavascriptInterface
    fun onDiarySync(date: String, mood: String, note: String, imageDataUrl: String) {
        try {
            if (isUpdatingFromNative) return
            MoodStorage.saveDiaryPreview(applicationContext, date, mood, note, imageDataUrl)
            WidgetSupport.refreshAll(applicationContext)
        } catch (e: Exception) {
        }
    }

    /**
     * 网页 -> 原生：v15.9+ 的「回忆预览」同步入口。
     *
     * 网页把最新一条记录的 date / mood / note / images / image 打包成一条 JSON 推过来，
     * 原生整份写入 preview_v2 并立刻 refreshAll()，所以保存日记后桌面卡片立即更新。
     * image 为空就明确表示「这条记录没图」，MoodStorage 会删掉旧图，卡片不会借用历史照片。
     */
    @JavascriptInterface
    fun syncWidgetData(payload: String) {
        try {
            // v15.9 页面不再实现 updateFromNative，不存在「原生注入 -> 网页回写」的循环，
            // 所以这里不做 isUpdatingFromNative 拦截，保证保存后立刻刷新卡片。
            val obj = org.json.JSONObject(payload)
            val date = obj.optString("date", "").trim()
            val mood = obj.optString("mood", "").trim()
            val note = obj.optString("note", "").trim()
            val image = obj.optString("image", "").trim()
            // 页面保存 / 编辑任意一条时都会刷新 savedAt：原生只认「最后保存」的那条，
            // 用户重新保存一条旧日记（含换图）后，桌面卡片就会切到这条。
            val savedAt = obj.optLong("savedAt", 0L)
            MoodStorage.saveDiaryPreview(applicationContext, date, mood, note, image, savedAt)
            WidgetSupport.refreshAll(applicationContext)
        } catch (e: Exception) {
        }
    }

    /** 兼容别名：网页里部分版本用的是 updateWidget / refreshWidget。 */
    @JavascriptInterface
    fun updateWidget(payload: String) = syncWidgetData(payload)

    @JavascriptInterface
    fun refreshWidget(payload: String) = syncWidgetData(payload)

    /**
     * 网页 -> 原生：同步音频播放状态，驱动锁屏 / 通知栏的媒体控制卡片。
     */
    @JavascriptInterface
    fun updateNowPlaying(
        title: String,
        subtitle: String,
        playing: Boolean,
        positionMs: Int,
        durationMs: Int
    ) {
        try {
            // 先把权限要下来：Android 13+ 没有 POST_NOTIFICATIONS 时，
            // MediaStyle 通知会被系统静默丢弃，下拉控制中心也就看不到播放卡片。
            requestNotificationPermissionIfNeeded()
            nowPlaying?.update(title, subtitle, playing, positionMs.toLong(), durationMs.toLong())
        } catch (e: Exception) {
        }
    }

    /** 网页 -> 原生：停止播放并撤掉媒体通知。 */
    @JavascriptInterface
    fun clearNowPlaying() {
        try {
            nowPlaying?.release()
        } catch (e: Exception) {
        }
    }

    /**
     * 建立 MediaSession，并把锁屏 / 耳机线控 / 通知栏的指令转回网页。
     *
     * v15.9 的页面提供的是 window.handleNativeMediaAction(action)：
     *   next / prev / play / pause / toggle
     * 旧版页面用的是 window.onMediaControl(action)，这里两种都调，互不冲突。
     */
    private fun setupNowPlaying() {
        val np = NowPlaying(this)
        // 关键：App 一启动就创建并激活 MediaSession，而不是等第一首歌播放。
        np.activate()
        np.onControl = { action ->
            val mapped = when (action) {
                "next" -> "next"
                "previous", "prev" -> "prev"
                "play_pause", "toggle" -> "toggle"
                "stop" -> "pause"
                else -> action
            }.replace(Regex("[^a-z_]"), "")
            sendToWeb("window.handleNativeMediaAction && window.handleNativeMediaAction('" + mapped + "');")
            sendToWeb("window.onMediaControl && window.onMediaControl('" + mapped + "');")
        }
        NowPlaying.bind(np)
        nowPlaying = np
    }

    /** 在主线程安全地执行一段网页脚本；页面未就绪时先排队。 */
    private fun sendToWeb(script: String) {
        runOnUiThread {
            val wv = webView
            if (wv == null || !pageReady) {
                synchronized(pendingWebActions) {
                    // 同一类指令只保留最后一条，避免锁屏连点后一次性切好几首
                    pendingWebActions.removeAll { it == script }
                    pendingWebActions.add(script)
                }
                return@runOnUiThread
            }
            try {
                wv.evaluateJavascript(script, null)
            } catch (e: Exception) {
            }
        }
    }

    /** Android 13+ 显示媒体通知需要通知权限，首次上报播放状态时动态申请一次。 */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (notificationPermissionAsked) return
        runOnUiThread {
            try {
                val granted = checkSelfPermission("android.permission.POST_NOTIFICATIONS") ==
                    PackageManager.PERMISSION_GRANTED
                if (granted) {
                    notificationPermissionAsked = true
                } else {
                    notificationPermissionAsked = true
                    requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), REQ_NOTIFY)
                }
            } catch (e: Exception) {
            }
        }
    }

    /** 通知权限结果：授予后立刻补发媒体通知，否则第一条播放通知会永久缺失。 */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFY) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) nowPlaying?.refresh()
        }
    }

    /**
     * 网页 -> 原生：保存海报 PNG 到系统相册。
     *
     * 为什么必须走原生：Android WebView 不认识 <a download> 属性，也不处理 data: / blob: 链接，
     * 所以网页里点「保存 PNG 到本地」在 WebView 中不会有任何反应。这里接收 dataURL 的 base64 部分，
     * 解码成 Bitmap 后写入 MediaStore（Android 10+）或 Pictures 公共目录（Android 9 及以下）。
     *
     * @return true 表示已成功写入相册，网页据此提示用户。
     */
    @JavascriptInterface
    fun savePosterBase64(dataUrl: String): Boolean {
        var saved = false
        try {
            val marker = "base64,"
            val idx = dataUrl.indexOf(marker)
            if (idx >= 0) {
                val base64 = dataUrl.substring(idx + marker.length)
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                if (bytes.isNotEmpty()) {
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap != null) {
                        saved = saveBitmapToGallery(bitmap)
                        bitmap.recycle()
                    }
                }
            }
        } catch (e: Exception) {
            saved = false
        }

        if (saved) {
            runOnUiThread {
                Toast.makeText(applicationContext, "海报已保存到相册（Pictures/MoodNote）", Toast.LENGTH_LONG).show()
            }
        }
        return saved
    }

    /** 把 Bitmap 写进相册，兼容 Android 10 分区存储。 */
    private fun saveBitmapToGallery(bitmap: Bitmap): Boolean {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(Date())
        val fileName = "moodnote_poster_" + stamp + ".png"
        var saved = false

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues()
                values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MoodNote")
                values.put(MediaStore.Images.Media.IS_PENDING, 1)

                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    val out = contentResolver.openOutputStream(uri)
                    if (out != null) {
                        out.use {
                            saved = bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                    }
                    if (saved) {
                        val done = ContentValues()
                        done.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, done, null, null)
                    } else {
                        contentResolver.delete(uri, null, null)
                    }
                }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "MoodNote")
                val ready = dir.exists() || dir.mkdirs()
                if (ready) {
                    val file = File(dir, fileName)
                    val stream = FileOutputStream(file)
                    stream.use {
                        saved = bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    if (saved) {
                        MediaScannerConnection.scanFile(
                            applicationContext,
                            arrayOf(file.absolutePath),
                            arrayOf("image/png"),
                            null
                        )
                    } else {
                        file.delete()
                    }
                }
            }
        } catch (e: Exception) {
            saved = false
        }

        return saved
    }


    /**
     * 网页 -> 原生：把文本文件（JSON 备份 / HTML 日记）写进系统公共「下载」目录。
     *
     * 网页侧调用的是 window.AndroidBridge.saveToDownloads(name, content, mime)。
     * Android 10+ 走 MediaStore.Downloads + RELATIVE_PATH="Download"，无需权限；
     * Android 9 及以下写入 Environment.DIRECTORY_DOWNLOADS 并通知媒体库。
     */
    @JavascriptInterface
    fun saveToDownloads(fileName: String, content: String, mime: String): Boolean {
        var saved = false
        try {
            val safeName = fileName.replace("/", "_").replace("\\", "_").trim().ifEmpty {
                "moodnote-backup.txt"
            }
            val type = mime.trim().ifEmpty { "application/octet-stream" }
            val bytes = content.toByteArray(Charsets.UTF_8)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues()
                values.put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                values.put(MediaStore.Downloads.MIME_TYPE, type)
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                values.put(MediaStore.Downloads.IS_PENDING, 1)

                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    val out = contentResolver.openOutputStream(uri)
                    if (out != null) {
                        out.use { it.write(bytes) }
                        saved = true
                    }
                    if (saved) {
                        val done = ContentValues()
                        done.put(MediaStore.Downloads.IS_PENDING, 0)
                        contentResolver.update(uri, done, null, null)
                    } else {
                        contentResolver.delete(uri, null, null)
                    }
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val ready = dir.exists() || dir.mkdirs()
                if (ready) {
                    val file = File(dir, safeName)
                    val stream = FileOutputStream(file)
                    stream.use { it.write(bytes) }
                    saved = file.exists() && file.length() > 0
                    if (saved) {
                        MediaScannerConnection.scanFile(
                            applicationContext,
                            arrayOf(file.absolutePath),
                            arrayOf(type),
                            null
                        )
                    }
                }
            }
        } catch (e: Exception) {
            saved = false
        }

        if (saved) {
            runOnUiThread {
                Toast.makeText(applicationContext, "已保存到手机「下载」目录", Toast.LENGTH_SHORT).show()
            }
        }
        return saved
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE_CHOOSER) return

        val callback = fileCallback ?: return
        fileCallback = null

        val list = ArrayList<Uri>()
        val seen = HashSet<String>()
        fun addUri(uri: Uri?) {
            if (uri == null) return
            val key = uri.toString()
            if (!seen.add(key)) return
            // v1.3：持久化读取权限，重启 App 后本地音乐仍可播放。
            // ACTION_OPEN_DOCUMENT 默认授予可持久化权限；个别 provider 不支持时忽略即可。
            try {
                // 只取 READ：只申请实际被授予的读权限，避免 WRITE 未授权时
                // 整次 takePersistableUriPermission 抛 SecurityException 导致读权限也没保存。
                contentResolver?.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: Exception) {
                // 有些 provider（尤其 ACTION_GET_CONTENT 回退路径）不支持持久化，忽略
            }
            list.add(uri)
        }
        if (resultCode == RESULT_OK && data != null) {
            // 多选：先遍历 clipData 的每一项（0 .. itemCount-1）
            val clip = data.clipData
            if (clip != null) {
                var i = 0
                while (i < clip.itemCount) {
                    addUri(clip.getItemAt(i)?.uri)
                    i++
                }
            }
            // 单选：再取 data.data（多选时两者可能都有，addUri 已去重）
            addUri(data.data)
        }

        // 取消选择时必须回调 null，否则下一次点击文件选择会失效
        if (list.isEmpty()) callback.onReceiveValue(null)
        else callback.onReceiveValue(list.toTypedArray())
    }

    /**
     * 返回键交给网页决定，避免「一按返回就直接退出 App」。
     *
     * 网页里的 window.handleAndroidBackPress() 会做三级处理：
     *   1. 有弹窗（海报 / 写日记 / 编辑资料…）先关弹窗 -> true
     *   2. 不在首页先切回首页 -> true
     *   3. 已经在首页、没有任何可退的 -> false
     *
     * 返回 true 时什么都不做；返回 false 才走系统默认返回（退出 App）。
     */
    override fun onBackPressed() {
        val wv = webView
        if (wv == null) {
            exitApp()
            return
        }

        // 包一层 IIFE + try/catch，确保任何异常都返回 "false"，不会卡住返回键
        val js = "(function(){try{return window.handleAndroidBackPress ? String(window.handleAndroidBackPress()) : \"false\";}catch(e){return \"false\";}})()"

        try {
            wv.evaluateJavascript(js) { value ->
                // evaluateJavascript 回调拿到的是 JSON 字面量："true" / "false" / null
                val raw = value?.trim()?.trim('"') ?: "false"
                if (!raw.equals("true", ignoreCase = true)) {
                    exitApp()
                }
            }
        } catch (e: Exception) {
            exitApp()
        }
    }

    /** 真正退出：交给系统默认返回行为（内部会 finish 当前 Activity）。 */
    private fun exitApp() {
        try {
            super.onBackPressed()
        } catch (e: Exception) {
            finish()
        }
    }

    override fun onDestroy() {
        val listener = keyboardLayoutListener
        if (listener != null) {
            try {
                rootView?.viewTreeObserver?.removeOnGlobalLayoutListener(listener)
            } catch (e: Exception) {
            }
        }
        keyboardLayoutListener = null
        rootView = null

        val callback = fileCallback
        if (callback != null) callback.onReceiveValue(null)
        fileCallback = null

        val np = nowPlaying
        if (np != null) {
            NowPlaying.unbind(np)
            np.release()
        }
        nowPlaying = null

        val wv = webView
        if (wv != null) wv.destroy()
        webView = null
        super.onDestroy()
    }

    companion object {
        private const val REQ_FILE_CHOOSER = 1001
        private const val REQ_STORAGE = 1002
        private const val REQ_NOTIFY = 1003
    }
}
