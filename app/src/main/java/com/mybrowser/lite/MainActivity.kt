package com.mybrowser.lite

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.net.*
import android.os.*
import android.security.keystore.*
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.view.*
import android.view.inputmethod.EditorInfo
import android.webkit.*
import android.widget.*
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import org.json.*
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs

class MainActivity : Activity() {

    companion object {
        private const val REQ_WALLPAPER = 101
        private const val REQ_EXPORT_JSON = 102
        private const val REQ_IMPORT_JSON = 103
        private const val MAX_HISTORY = 200
        private const val MAX_ALIVE_TABS = 2
        private const val CACHE_LIMIT_BYTES = 50L * 1024 * 1024
    }

    data class Tab(
        val id: String = System.nanoTime().toString(),
        var title: String = "主页",
        var url: String = "about:home",
        var webView: WebView? = null,
        var savedState: Bundle? = null,
        var lastUsed: Long = System.currentTimeMillis()
    )

    private val io = Executors.newCachedThreadPool()
    private lateinit var prefs: SharedPreferences
    private lateinit var gmPrefs: SharedPreferences
    private lateinit var vaultPrefs: SharedPreferences

    // 状态与配置
    private val tabs = mutableListOf<Tab>()
    private var activeTabIdx = 0
    private var engineIdx = 0
    private var isIncognito = false
    private var isDark = false
    private var isEyeCare = false
    private var isNoImage = false
    private var isAdBlock = true
    private var isWeakNetTextFirst = true
    private var uaMode = 0 // 0=手机, 1=电脑, 2=iPad

    private val engines = listOf(
        "必应" to "https://cn.bing.com/search?q=",
        "百度" to "https://www.baidu.com/s?wd=",
        "Google" to "https://www.google.com/search?q="
    )
    private val adHosts = mutableSetOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "pos.baidu.com", "cpro.baidu.com", "hm.baidu.com",
        "adservice.google.com", "tanx.com", "mmstat.com", "ads.pubmatic.com"
    )
    private val sniffedResources = linkedSetOf<String>()
    private val bookmarks = mutableListOf<Pair<String, String>>()
    private val historyList = mutableListOf<Pair<String, String>>()
    private val userscripts = mutableListOf<JSONObject>()

    // 视图组件
    private lateinit var rootLayout: FrameLayout
    private lateinit var mainCol: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var contentFrame: FrameLayout
    private lateinit var homeView: ScrollView
    private lateinit var homeBgLayout: LinearLayout
    private lateinit var bookmarkGrid: GridLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var bottomBar: LinearLayout
    private lateinit var tabCountBtn: TextView
    private lateinit var incognitoTag: TextView
    private lateinit var eyeCareOverlay: View

    // 边缘手势追踪
    private var edgeStartX = 0f
    private var edgeStartY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("mb_config", MODE_PRIVATE)
        gmPrefs = getSharedPreferences("mb_gm", MODE_PRIVATE)
        vaultPrefs = getSharedPreferences("mb_vault", MODE_PRIVATE)

        loadLocalData()
        setupSafeCutoutWindow()
        buildUI() // 纯代码秒级构建主页，延迟创建 WebView 实现毫秒级冷启动

        tabs.add(Tab())
        handleIncomingIntent(intent)
        renderHome()
        switchTab(0)

        // 后台检查缓存上限自动清理
        io.execute { cleanCacheIfExceeded() }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIncomingIntent(it) }
    }

    private fun handleIncomingIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) {
            intent.dataString?.let { url ->
                if (url.startsWith("http")) {
                    tabs.add(Tab(title = url, url = url))
                    switchTab(tabs.size - 1)
                }
            }
        }
    }

    // ==================== 1. 安全区与刘海适配 ====================
    private fun setupSafeCutoutWindow() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ==================== 2. 纯原生 UI 构建（零 XML 膨胀） ====================
    private fun buildUI() {
        rootLayout = FrameLayout(this)
        mainCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 顶部地址栏（浏览网页时显示）
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
        }
        urlInput = EditText(this).apply {
            hint = "输入网址或搜索"
            textSize = 13f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = roundBg(Color.parseColor("#18000000"), dp(16).toFloat())
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_SEARCH) {
                    loadInputUrl(text.toString()); hideKeyboard(this); true
                } else false
            }
        }
        val refreshBtn = miniBtn("↻") { activeWebView()?.reload() }
        val sniffBtn = miniBtn("嗅探") { showSniffDialog() }
        topBar.addView(urlInput, LinearLayout.LayoutParams(0, dp(34), 1f))
        topBar.addView(refreshBtn)
        topBar.addView(sniffBtn)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }

        // 中部容器：主页 + WebView容器
        contentFrame = FrameLayout(this)

        // 极简主页
        homeView = ScrollView(this).apply { isFillViewport = true }
        homeBgLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(72), dp(20), dp(24))
        }
        incognitoTag = TextView(this).apply {
            text = "无痕浏览中 · 不存记录"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = roundBg(Color.DKGRAY, dp(10).toFloat())
            visibility = View.GONE
        }
        val brandTv = TextView(this).apply {
            text = "我的浏览器"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(18))
        }
        val searchCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(6), dp(4))
            background = roundBg(Color.parseColor("#E6FFFFFF"), dp(24).toFloat())
        }
        val engBtn = TextView(this).apply {
            text = "${engines[engineIdx].first} ▾"
            textSize = 13f
            setTextColor(Color.parseColor("#2563EB"))
            setPadding(dp(4), dp(8), dp(8), dp(8))
            setOnClickListener {
                engineIdx = (engineIdx + 1) % engines.size
                text = "${engines[engineIdx].first} ▾"
                saveLocalData()
            }
        }
        val searchEt = EditText(this).apply {
            hint = "极简搜索 / 输入网址"
            textSize = 14f
            isSingleLine = true
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ ->
                loadInputUrl(text.toString()); text.clear(); hideKeyboard(this); true
            }
        }
        val goBtn = Button(this).apply {
            text = "前往"
            textSize = 12f
            setTextColor(Color.WHITE)
            background = roundBg(Color.parseColor("#2563EB"), dp(18).toFloat())
            setOnClickListener {
                loadInputUrl(searchEt.text.toString()); searchEt.text.clear(); hideKeyboard(searchEt)
            }
        }
        searchCard.addView(engBtn)
        searchCard.addView(searchEt, LinearLayout.LayoutParams(0, dp(40), 1f))
        searchCard.addView(goBtn, LinearLayout.LayoutParams(dp(56), dp(34)))

        bookmarkGrid = GridLayout(this).apply {
            columnCount = 4
            setPadding(0, dp(26), 0, 0)
        }
        homeBgLayout.addView(incognitoTag)
        homeBgLayout.addView(brandTv)
        homeBgLayout.addView(searchCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        homeBgLayout.addView(bookmarkGrid, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        homeView.addView(homeBgLayout)

        webContainer = FrameLayout(this).apply { visibility = View.GONE }
        contentFrame.addView(homeView)
        contentFrame.addView(webContainer)

        // 底部单手操作栏
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#F7FFFFFF"))
        }
        tabCountBtn = TextView(this).apply {
            text = "1"
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setStroke(dp(2), Color.DKGRAY)
                cornerRadius = dp(4).toFloat()
            }
        }
        bottomBar.addView(navBtn("←", "后退") { goBackOrHome() }, LinearLayout.LayoutParams(0, dp(50), 1f))
        bottomBar.addView(navBtn("→", "前进") { activeWebView()?.takeIf { it.canGoForward() }?.goForward() }, LinearLayout.LayoutParams(0, dp(50), 1f))
        bottomBar.addView(navBtn("⌂", "主页") { goHome() }, LinearLayout.LayoutParams(0, dp(50), 1f))
        val tabHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(tabCountBtn, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(TextView(this@MainActivity).apply { text = "标签"; textSize = 10f; gravity = Gravity.CENTER })
            setOnClickListener { showTabsDialog() }
        }
        bottomBar.addView(tabHolder, LinearLayout.LayoutParams(0, dp(50), 1f))
        bottomBar.addView(navBtn("☰", "菜单") { showMainMenu() }, LinearLayout.LayoutParams(0, dp(50), 1f))

        mainCol.addView(topBar)
        mainCol.addView(progressBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2)))
        mainCol.addView(contentFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        mainCol.addView(bottomBar)

        // 护眼滤蓝光遮罩（不拦截点击事件）
        eyeCareOverlay = View(this).apply {
            setBackgroundColor(Color.parseColor("#24FFAA00"))
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        rootLayout.addView(mainCol)
        rootLayout.addView(eyeCareOverlay)

        // 安全区 Insets 动态适配刘海与手势导航条
        rootLayout.setOnApplyWindowInsetsListener { _, insets ->
            val topPad: Int
            val botPad: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                topPad = sys.top; botPad = sys.bottom
            } else {
                @Suppress("DEPRECATION")
                topPad = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                botPad = insets.systemWindowInsetBottom
            }
            mainCol.setPadding(0, topPad, 0, botPad)
            insets
        }
        setContentView(rootLayout)
        applyWallpaperAndTheme()
    }

    private fun roundBg(color: Int, r: Float) = GradientDrawable().apply {
        setColor(color); cornerRadius = r
    }

    private fun miniBtn(txt: String, onClick: () -> Unit) = TextView(this).apply {
        text = txt; textSize = 12f; setPadding(dp(8), dp(6), dp(8), dp(6))
        setOnClickListener { onClick() }
    }

    private fun navBtn(ico: String, label: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        addView(TextView(this@MainActivity).apply { text = ico; textSize = 16f; gravity = Gravity.CENTER })
        addView(TextView(this@MainActivity).apply { text = label; textSize = 10f; gravity = Gravity.CENTER })
        setOnClickListener { onClick() }
    }

    // ==================== 3. 边缘左右滑手势前进/后退 ====================
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { edgeStartX = ev.rawX; edgeStartY = ev.rawY }
            MotionEvent.ACTION_UP -> {
                val dx = ev.rawX - edgeStartX
                val dy = abs(ev.rawY - edgeStartY)
                val w = rootLayout.width
                if (dy < dp(50)) {
                    if (edgeStartX < dp(24) && dx > dp(72)) { goBackOrHome(); return true }
                    if (edgeStartX > w - dp(24) && dx < -dp(72)) {
                        activeWebView()?.takeIf { it.canGoForward() }?.goForward(); return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // ==================== 4. 极简主页与书签 ====================
    private fun renderHome() {
        bookmarkGrid.removeAllViews()
        val items = bookmarks + ("+" to "__ADD__")
        items.forEach { (title, url) ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                val icon = TextView(this@MainActivity).apply {
                    text = if (url == "__ADD__") "+" else title.take(1).uppercase()
                    textSize = 18f; gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#2563EB"))
                    background = roundBg(Color.parseColor("#DCFFFFFF"), dp(14).toFloat())
                }
                val lbl = TextView(this@MainActivity).apply {
                    text = if (url == "__ADD__") "添加" else title
                    textSize = 11f; gravity = Gravity.CENTER; maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                }
                addView(icon, LinearLayout.LayoutParams(dp(46), dp(46)))
                addView(lbl)
                setOnClickListener {
                    if (url == "__ADD__") showAddBookmarkDialog() else loadInputUrl(url)
                }
                if (url != "__ADD__") {
                    setOnLongClickListener {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(title)
                            .setItems(arrayOf("打开", "删除书签")) { _, w ->
                                if (w == 0) loadInputUrl(url)
                                else { bookmarks.removeAll { it.first == title && it.second == url }; saveLocalData(); renderHome() }
                            }.show()
                        true
                    }
                }
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0; columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            bookmarkGrid.addView(cell, lp)
        }
    }

    // ==================== 5. 安全 WebView 与多标签内存回收 ====================
    private fun activeTab() = tabs[activeTabIdx]
    private fun activeWebView(): WebView? = activeTab().webView

    private fun createSafeWebView(): WebView? {
        return try {
            WebView(this).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    setSupportZoom(true)
                    builtInZoomControls = true
                    displayZoomControls = false
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = false
                    allowFileAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
                applyWebViewPolicies(this)
                attachJsBridge(this)
                setupWebClients(this)
                setupLongPressAndDownload(this)
            }
        } catch (e: Throwable) {
            toast("系统 WebView 异常，请稍候再试")
            null
        }
    }

    private fun applyWebViewPolicies(wv: WebView) {
        val cm = CookieManager.getInstance()
        if (isIncognito) {
            cm.setAcceptCookie(false)
            cm.removeAllCookies(null)
            wv.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            wv.settings.saveFormData = false
        } else {
            cm.setAcceptCookie(true)
            wv.settings.cacheMode = WebSettings.LOAD_DEFAULT
        }
        val weakText = isWeakNetTextFirst && isWeakNetwork()
        val blockImg = isNoImage || weakText
        wv.settings.loadsImagesAutomatically = !blockImg
        wv.settings.blockNetworkImage = blockImg
        wv.settings.userAgentString = when (uaMode) {
            1 -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36"
            2 -> "Mozilla/5.0 (iPad; CPU OS 17_5 like Mac OS X) AppleWebKit/605.1.15 Version/17.5 Mobile/15E148 Safari/604.1"
            else -> WebSettings.getDefaultUserAgent(this)
        }
        applyWebDarkMode(wv)
    }

    private fun applyWebDarkMode(wv: WebView) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wv.settings.isAlgorithmicDarkeningAllowed = isDark
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            wv.settings.forceDark = if (isDark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
        } else {
            val css = if (isDark) "html{filter:invert(90%) hue-rotate(180deg);background:#121212!important;}img,video{filter:invert(100%) hue-rotate(180deg);}" else "html{filter:none;}"
            wv.evaluateJavascript("(function(){var s=document.getElementById('_mbd');if(!s){s=document.createElement('style');s.id='_mbd';document.head.appendChild(s);}s.innerText='$css';})();", null)
        }
    }

    private fun isWeakNetwork(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return true
        return !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.linkDownstreamBandwidthKbps < 1500
    }

    private fun setupWebClients(wv: WebView) {
        val emptyResp = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, req: WebResourceRequest?): WebResourceResponse? {
                val url = req?.url?.toString() ?: return super.shouldInterceptRequest(view, req)
                val host = req.url.host?.lowercase() ?: ""
                if (isAdBlock && adHosts.any { host == it || host.endsWith(".$it") }) return emptyResp
                val clean = url.substringBefore("?").lowercase()
                if (clean.endsWith(".mp4") || clean.endsWith(".m3u8") || clean.endsWith(".mp3") || clean.endsWith(".m4a")) {
                    synchronized(sniffedResources) { sniffedResources.add(url) }
                }
                return super.shouldInterceptRequest(view, req)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, req: WebResourceRequest?): Boolean {
                val uri = req?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") return false
                // 外部 App 协议可控唤起
                runOnUiThread {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("外部应用跳转")
                        .setMessage("网页请求打开外部应用 ($scheme://)，是否允许？")
                        .setPositiveButton("允许") { _, _ ->
                            runCatching {
                                val itn = if (scheme == "intent") Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                                else Intent(Intent.ACTION_VIEW, uri)
                                startActivity(itn)
                            }.onFailure { toast("未安装对应应用") }
                        }
                        .setNegativeButton("拦截", null).show()
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (view != null && url != null) {
                    activeTab().url = url
                    urlInput.setText(url)
                    injectUserscripts(view, url, "document-start")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (view == null || url == null) return
                activeTab().title = view.title ?: url
                activeTab().url = url
                if (!isIncognito && url.startsWith("http")) {
                    historyList.add(0, activeTab().title to url)
                    if (historyList.size > MAX_HISTORY) historyList.subList(MAX_HISTORY, historyList.size).clear()
                    saveLocalData()
                }
                applyWebDarkMode(view)
                injectUserscripts(view, url, "document-end")
                injectPasswordHook(view, url)
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // 内核崩溃容错不闪退，自动销毁并重载
                tabs.forEach { if (it.webView == view) { webContainer.removeView(view); view?.destroy(); it.webView = null } }
                toast("网页渲染已自动恢复")
                switchTab(activeTabIdx)
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                progressBar.progress = newProgress
            }

            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                if (!isUserGesture) { toast("已拦截恶意自动弹窗"); return false }
                view?.hitTestResult?.extra?.let { view.loadUrl(it) }
                return false
            }
        }
    }

    // ==================== 6. 长按图片保存/识码 & 强制下载拦截 ====================
    private fun setupLongPressAndDownload(wv: WebView) {
        wv.setDownloadListener { url, ua, _, mime, len ->
            val sizeText = if (len > 0) "${len / 1024} KB" else "未知大小"
            AlertDialog.Builder(this)
                .setTitle("拦截到文件下载")
                .setMessage("确认下载文件？($sizeText)\n$url")
                .setPositiveButton("系统断点下载") { _, _ -> enqueueDownload(url, ua, mime) }
                .setNegativeButton("取消", null).show()
        }

        wv.setOnLongClickListener {
            val hit = wv.hitTestResult
            if (hit.type == WebView.HitTestResult.IMAGE_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                val imgUrl = hit.extra ?: return@setOnLongClickListener false
                AlertDialog.Builder(this)
                    .setTitle("图片操作")
                    .setItems(arrayOf("保存图片", "识别二维码")) { _, idx ->
                        if (idx == 0) enqueueDownload(imgUrl, wv.settings.userAgentString, "image/jpeg")
                        else decodeQrFromUrl(imgUrl)
                    }.show()
                true
            } else false
        }
    }

    private fun enqueueDownload(url: String, ua: String, mime: String?) {
        runCatching {
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            val name = URLUtil.guessFileName(url, null, mime)
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(name)
                addRequestHeader("User-Agent", ua)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    setDestinationInExternalFilesDir(this@MainActivity, Environment.DIRECTORY_DOWNLOADS, name)
                } else {
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                }
            }
            dm.enqueue(req)
            toast("已交由系统下载管理器断点续传")
        }.onFailure { toast("下载启动失败") }
    }

    private fun decodeQrFromUrl(imgUrl: String) {
        toast("正在识码...")
        io.execute {
            val text = runCatching {
                val conn = URL(imgUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                val bmp = BitmapFactory.decodeStream(conn.inputStream) ?: return@runCatching null
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                val res = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bmp.width, bmp.height, px))))
                bmp.recycle()
                res.text
            }.getOrNull()
            runOnUiThread {
                if (text == null) toast("未识别到二维码")
                else AlertDialog.Builder(this)
                    .setTitle("二维码内容")
                    .setMessage(text)
                    .setPositiveButton("打开/复制") { _, _ ->
                        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("qr", text))
                        if (text.startsWith("http")) loadInputUrl(text) else toast("已复制内容")
                    }.setNegativeButton("关闭", null).show()
            }
        }
    }

    // ==================== 7. 标签切换、休眠回收与后台冻结 ====================
    private fun switchTab(idx: Int) {
        if (idx !in tabs.indices) return
        tabs.getOrNull(activeTabIdx)?.webView?.let { it.onPause(); it.visibility = View.GONE }
        activeTabIdx = idx
        val t = tabs[idx]
        t.lastUsed = System.currentTimeMillis()
        tabCountBtn.text = tabs.size.toString()

        if (t.url == "about:home") {
            homeView.visibility = View.VISIBLE
            webContainer.visibility = View.GONE
            topBar.visibility = View.GONE
            return
        }
        homeView.visibility = View.GONE
        webContainer.visibility = View.VISIBLE
        topBar.visibility = View.VISIBLE
        urlInput.setText(t.url)

        if (t.webView == null) {
            val wv = createSafeWebView() ?: return
            t.webView = wv
            webContainer.addView(wv)
            if (t.savedState != null) wv.restoreState(t.savedState!!) else wv.loadUrl(t.url)
        } else {
            t.webView?.visibility = View.VISIBLE
            t.webView?.onResume()
            applyWebViewPolicies(t.webView!!)
        }
        recycleOldTabs(false)
    }

    private fun recycleOldTabs(aggressive: Boolean) {
        val limit = if (aggressive) 0 else MAX_ALIVE_TABS - 1
        val inactive = tabs.filterIndexed { i, t -> i != activeTabIdx && t.webView != null }
        if (inactive.size > limit) {
            inactive.sortedBy { it.lastUsed }.take(inactive.size - limit).forEach { tab ->
                tab.webView?.let { wv ->
                    tab.savedState = Bundle().also { wv.saveState(it) }
                    webContainer.removeView(wv)
                    wv.stopLoading(); wv.destroy()
                }
                tab.webView = null
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) recycleOldTabs(true)
    }

    override fun onStop() {
        super.onStop()
        activeWebView()?.let { it.onPause(); it.pauseTimers() }
    }

    override fun onStart() {
        super.onStart()
        activeWebView()?.let { it.resumeTimers(); it.onResume() }
    }

    // ==================== 8. 油猴脚本、网页翻译 & 硬件加密密码 ====================
    private fun attachJsBridge(wv: WebView) {
        wv.addJavascriptInterface(object {
            @JavascriptInterface fun gmGet(k: String, d: String) = gmPrefs.getString(k, d) ?: d
            @JavascriptInterface fun gmSet(k: String, v: String) { gmPrefs.edit().putString(k, v).apply() }

            @JavascriptInterface
            fun onFormSubmit(host: String, user: String, pass: String) {
                if (isIncognito || user.isBlank() || pass.isBlank()) return
                runOnUiThread {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("保存密码")
                        .setMessage("是否加密保存 $host 的账号密码？")
                        .setPositiveButton("保存") { _, _ -> saveEncryptedPwd(host, user, pass); toast("已加密保存") }
                        .setNegativeButton("忽略", null).show()
                }
            }

            @JavascriptInterface
            fun translateBatch(textsJson: String) {
                io.execute {
                    runCatching {
                        val arr = JSONArray(textsJson)
                        val joined = (0 until arr.length()).joinToString("\n") { arr.getString(it) }
                        val api = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=zh-CN&dt=t&q=${java.net.URLEncoder.encode(joined, "UTF-8")}"
                        val resp = (URL(api).openConnection() as HttpURLConnection).run {
                            connectTimeout = 6000; inputStream.bufferedReader().readText()
                        }
                        val outer = JSONArray(resp).getJSONArray(0)
                        val sb = StringBuilder()
                        for (i in 0 until outer.length()) sb.append(outer.getJSONArray(i).getString(0))
                        val lines = JSONArray(sb.toString().split("\n"))
                        runOnUiThread { wv.evaluateJavascript("window._mbApplyTrans && window._mbApplyTrans($lines);", null) }
                    }.onFailure { runOnUiThread { toast("翻译服务不可达") } }
                }
            }
        }, "_MB")
    }

    private fun injectUserscripts(wv: WebView, url: String, stage: String) {
        val shim = "window.GM_getValue=function(k,d){return _MB.gmGet(k,String(d??''));};window.GM_setValue=function(k,v){_MB.gmSet(k,String(v));};"
        userscripts.forEach { s ->
            if (!s.optBoolean("enabled", true)) return@forEach
            if (s.optString("runAt", "document-end") != stage) return@forEach
            val matches = s.optString("match", "*")
            val hit = matches.split(",").any { p ->
                val pat = p.trim()
                pat == "*" || pat == "<all_urls>" || Regex(pat.replace(".", "\\.").replace("*", ".*")).containsMatchIn(url)
            }
            if (hit) wv.evaluateJavascript("(function(){$shim\n${s.optString("code")}\n})();", null)
        }
    }

    private fun triggerWebTranslate() {
        val wv = activeWebView() ?: return toast("请先打开网页")
        toast("正在翻译网页...")
        val js = """
            (function(){
                var nodes=[], texts=[];
                var w=document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, null, false);
                var n;
                while((n=w.nextNode()) && nodes.length<80){
                    var t=n.nodeValue.trim();
                    if(t.length>2 && !/^(script|style)$/i.test(n.parentNode.tagName)){ nodes.push(n); texts.push(t); }
                }
                window._mbApplyTrans=function(arr){ for(var i=0;i<Math.min(nodes.length,arr.length);i++){ if(arr[i]) nodes[i].nodeValue=arr[i]; } };
                if(texts.length) _MB.translateBatch(JSON.stringify(texts));
            })();
        """.trimIndent()
        wv.evaluateJavascript(js, null)
    }

    private fun getVaultKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("mb_vault_k", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("mb_vault_k", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun saveEncryptedPwd(host: String, user: String, pass: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, getVaultKey()) }
        val json = JSONObject().put("u", user).put("p", pass).toString()
        val enc = cipher.doFinal(json.toByteArray())
        val payload = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP)
        vaultPrefs.edit().putString(host, payload).apply()
    }

    private fun getDecryptedPwd(host: String): Pair<String, String>? {
        val raw = vaultPrefs.getString(host, null) ?: return null
        val p = raw.split(":")
        if (p.size != 2) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getVaultKey(), GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP)))
            val obj = JSONObject(String(cipher.doFinal(Base64.decode(p[1], Base64.NO_WRAP))))
            obj.getString("u") to obj.getString("p")
        }.getOrNull()
    }

    private fun injectPasswordHook(wv: WebView, url: String) {
        if (isIncognito) return
        val host = Uri.parse(url).host ?: return
        val cred = getDecryptedPwd(host)
        val fillJs = if (cred != null) {
            val u = JSONObject.quote(cred.first); val p = JSONObject.quote(cred.second)
            "var pw=document.querySelector('input[type=password]');if(pw){var f=pw.form||document;var ui=f.querySelector('input[type=text],input[type=email],input[type=tel]');if(ui)ui.value=$u;pw.value=$p;}"
        } else ""
        val capJs = "document.addEventListener('submit',function(e){var pw=e.target.querySelector('input[type=password]');if(!pw)return;var ui=e.target.querySelector('input[type=text],input[type=email],input[type=tel]');if(ui)_MB.onFormSubmit('$host',ui.value,pw.value);},true);"
        wv.evaluateJavascript("(function(){$fillJs$capJs})();", null)
    }

    // ==================== 9. 导航、菜单与备份同步 ====================
    private fun loadInputUrl(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        val url = when {
            q.startsWith("http://") || q.startsWith("https://") -> q
            q.contains(".") && !q.contains(" ") -> "https://$q"
            else -> engines[engineIdx].second + Uri.encode(q)
        }
        activeTab().url = url
        activeTab().title = url
        switchTab(activeTabIdx)
    }

    private fun goHome() {
        activeTab().url = "about:home"
        activeTab().title = "主页"
        activeWebView()?.loadUrl("about:blank")
        switchTab(activeTabIdx)
    }

    private fun goBackOrHome() {
        val wv = activeWebView()
        if (activeTab().url != "about:home" && wv != null && wv.canGoBack()) wv.goBack()
        else if (activeTab().url != "about:home") goHome()
        else toast("已在主页")
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (activeTab().url != "about:home") goBackOrHome() else super.onBackPressed()
    }

    private fun showMainMenu() {
        val items = arrayOf(
            if (isIncognito) "退出无痕模式" else "开启无痕模式",
            if (isDark) "关闭夜间模式" else "开启夜间模式",
            if (isEyeCare) "关闭护眼模式" else "开启护眼模式",
            if (isNoImage) "关闭无图模式" else "开启无图模式",
            if (isAdBlock) "广告拦截: 开" else "广告拦截: 关",
            "切换 UA (当前: ${listOf("手机","电脑","iPad")[uaMode]})",
            "翻译当前网页",
            "历史记录 (${historyList.size})",
            "油猴脚本管理 (${userscripts.size})",
            "设置本地主页壁纸 / 恢复默认",
            "备份导出 .json / 导入 / WebDAV",
            "一键清理缓存与历史"
        )
        AlertDialog.Builder(this).setTitle("我的浏览器 · 工具箱").setItems(items) { _, w ->
            when (w) {
                0 -> { isIncognito = !isIncognito; applyWallpaperAndTheme(); activeWebView()?.let { applyWebViewPolicies(it) } }
                1 -> { isDark = !isDark; applyWallpaperAndTheme(); activeWebView()?.let { applyWebDarkMode(it) }; saveLocalData() }
                2 -> { isEyeCare = !isEyeCare; applyWallpaperAndTheme(); saveLocalData() }
                3 -> { isNoImage = !isNoImage; activeWebView()?.let { applyWebViewPolicies(it) }; saveLocalData() }
                4 -> { isAdBlock = !isAdBlock; saveLocalData() }
                5 -> { uaMode = (uaMode + 1) % 3; activeWebView()?.let { applyWebViewPolicies(it); it.reload() }; saveLocalData() }
                6 -> triggerWebTranslate()
                7 -> showHistoryDialog()
                8 -> showScriptsDialog()
                9 -> showWallpaperDialog()
                10 -> showBackupDialog()
                11 -> {
                    historyList.clear(); activeWebView()?.clearCache(true); CookieManager.getInstance().removeAllCookies(null)
                    saveLocalData(); toast("已清理缓存与历史")
                }
            }
        }.show()
    }

    private fun showTabsDialog() {
        val names = tabs.mapIndexed { i, t -> "${if (i == activeTabIdx) "● " else ""}${t.title}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("标签页 (${tabs.size})")
            .setItems(names) { _, i -> switchTab(i) }
            .setPositiveButton("新建标签") { _, _ -> tabs.add(Tab()); switchTab(tabs.size - 1) }
            .setNegativeButton("关闭当前") { _, _ ->
                if (tabs.size > 1) {
                    tabs[activeTabIdx].webView?.let { webContainer.removeView(it); it.destroy() }
                    tabs.removeAt(activeTabIdx)
                    activeTabIdx = (activeTabIdx - 1).coerceAtLeast(0)
                    switchTab(activeTabIdx)
                }
            }.show()
    }

    private fun showAddBookmarkDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), 0) }
        val tEt = EditText(this).apply { hint = "名称" }
        val uEt = EditText(this).apply { hint = "网址 (https://...)" }
        box.addView(tEt); box.addView(uEt)
        AlertDialog.Builder(this).setTitle("添加书签").setView(box)
            .setPositiveButton("保存") { _, _ ->
                val t = tEt.text.toString().trim(); var u = uEt.text.toString().trim()
                if (t.isNotEmpty() && u.isNotEmpty()) {
                    if (!u.startsWith("http")) u = "https://$u"
                    bookmarks.add(t to u); saveLocalData(); renderHome()
                }
            }.setNegativeButton("取消", null).show()
    }

    private fun showHistoryDialog() {
        val arr = historyList.map { "${it.first}\n${it.second}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("历史记录")
            .setItems(arr) { _, i -> loadInputUrl(historyList[i].second) }
            .setPositiveButton("清空") { _, _ -> historyList.clear(); saveLocalData() }
            .setNegativeButton("关闭", null).show()
    }

    private fun showSniffDialog() {
        val list = synchronized(sniffedResources) { sniffedResources.toList() }
        if (list.isEmpty()) return toast("当前未嗅探到音视频资源")
        AlertDialog.Builder(this).setTitle("嗅探到的媒体资源")
            .setItems(list.toTypedArray()) { _, i -> enqueueDownload(list[i], activeWebView()?.settings?.userAgentString ?: "", null) }
            .show()
    }

    private fun showScriptsDialog() {
        val arr = userscripts.map { "${if (it.optBoolean("enabled", true)) "[开] " else "[关] "}${it.optString("name")}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("油猴脚本")
            .setItems(arr) { _, i ->
                val s = userscripts[i]
                s.put("enabled", !s.optBoolean("enabled", true)); saveLocalData()
            }
            .setPositiveButton("安装新脚本") { _, _ ->
                val et = EditText(this).apply { hint = "粘贴 // ==UserScript== 代码"; minLines = 4 }
                AlertDialog.Builder(this).setTitle("安装油猴脚本").setView(et)
                    .setPositiveButton("安装") { _, _ ->
                        val raw = et.text.toString()
                        val name = Regex("//\\s*@name\\s+(.+)").find(raw)?.groupValues?.get(1)?.trim() ?: "脚本${userscripts.size + 1}"
                        val runAt = Regex("//\\s*@run-at\\s+(.+)").find(raw)?.groupValues?.get(1)?.trim() ?: "document-end"
                        val match = Regex("//\\s*@match\\s+(.+)").findAll(raw).joinToString(",") { it.groupValues[1].trim() }.ifEmpty { "*" }
                        userscripts.add(JSONObject().put("name", name).put("runAt", runAt).put("match", match).put("code", raw).put("enabled", true))
                        saveLocalData(); toast("已安装: $name")
                    }.show()
            }.show()
    }

    private fun showWallpaperDialog() {
        AlertDialog.Builder(this).setTitle("主页壁纸")
            .setItems(arrayOf("从相册选择图片", "清除壁纸恢复纯色")) { _, w ->
                if (w == 0) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), REQ_WALLPAPER)
                } else {
                    File(filesDir, "wallpaper.jpg").delete(); applyWallpaperAndTheme()
                }
            }.show()
    }

    private fun showBackupDialog() {
        AlertDialog.Builder(this).setTitle("免账号备份与同步")
            .setItems(arrayOf("导出 .json 备份文件", "导入 .json 恢复数据", "WebDAV 上传/拉取同步")) { _, w ->
                @Suppress("DEPRECATION")
                when (w) {
                    0 -> startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"; putExtra(Intent.EXTRA_TITLE, "mybrowser-backup.json")
                    }, REQ_EXPORT_JSON)
                    1 -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                    }, REQ_IMPORT_JSON)
                    2 -> showWebDavDialog()
                }
            }.show()
    }

    private fun showWebDavDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), 0) }
        val urlEt = EditText(this).apply { hint = "WebDAV 文件地址"; setText(prefs.getString("wd_url", "")) }
        val usrEt = EditText(this).apply { hint = "用户名"; setText(prefs.getString("wd_usr", "")) }
        val pwdEt = EditText(this).apply { hint = "密码"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setText(prefs.getString("wd_pwd", "")) }
        box.addView(urlEt); box.addView(usrEt); box.addView(pwdEt)
        AlertDialog.Builder(this).setTitle("WebDAV 同步").setView(box)
            .setPositiveButton("上传备份") { _, _ -> runWebDav("PUT", urlEt.text.toString(), usrEt.text.toString(), pwdEt.text.toString()) }
            .setNeutralButton("拉取恢复") { _, _ -> runWebDav("GET", urlEt.text.toString(), usrEt.text.toString(), pwdEt.text.toString()) }
            .show()
    }

    private fun runWebDav(method: String, url: String, user: String, pass: String) {
        prefs.edit().putString("wd_url", url).putString("wd_usr", user).putString("wd_pwd", pass).apply()
        io.execute {
            val msg = runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    setRequestProperty("Authorization", "Basic " + Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP))
                }
                if (method == "PUT") {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(buildBackupJson().toByteArray()) }
                    if (conn.responseCode in 200..299) "WebDAV 上传成功" else "上传失败: ${conn.responseCode}"
                } else {
                    if (conn.responseCode == 200) {
                        restoreFromBackupJson(conn.inputStream.bufferedReader().readText()); "WebDAV 恢复成功"
                    } else "拉取失败: ${conn.responseCode}"
                }
            }.getOrElse { "同步异常: ${it.message}" }
            runOnUiThread { renderHome(); applyWallpaperAndTheme(); toast(msg) }
        }
    }

    @Deprecated("Legacy activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data ?: return
        if (res != RESULT_OK) return
        when (req) {
            REQ_WALLPAPER -> io.execute {
                contentResolver.openInputStream(uri)?.use { inp ->
                    File(filesDir, "wallpaper.jpg").outputStream().use { inp.copyTo(it) }
                }
                runOnUiThread { applyWallpaperAndTheme(); toast("壁纸已设置") }
            }
            REQ_EXPORT_JSON -> io.execute {
                contentResolver.openOutputStream(uri)?.use { it.write(buildBackupJson().toByteArray()) }
                runOnUiThread { toast("导出成功") }
            }
            REQ_IMPORT_JSON -> io.execute {
                val txt = contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: return@execute
                restoreFromBackupJson(txt)
                runOnUiThread { renderHome(); applyWallpaperAndTheme(); toast("恢复成功") }
            }
        }
    }

    private fun applyWallpaperAndTheme() {
        incognitoTag.visibility = if (isIncognito) View.VISIBLE else View.GONE
        eyeCareOverlay.visibility = if (isEyeCare) View.VISIBLE else View.GONE
        val wpFile = File(filesDir, "wallpaper.jpg")
        if (wpFile.exists()) {
            homeView.background = BitmapDrawable(resources, BitmapFactory.decodeFile(wpFile.absolutePath))
        } else {
            homeView.setBackgroundColor(if (isDark) Color.parseColor("#121316") else Color.parseColor("#F5F6F8"))
        }
        val barBg = if (isDark) Color.parseColor("#EE1A1C20") else Color.parseColor("#F7FFFFFF")
        bottomBar.setBackgroundColor(barBg)
        topBar.setBackgroundColor(barBg)
    }

    private fun buildBackupJson(): String = JSONObject().apply {
        put("app", "com.mybrowser.lite")
        put("bookmarks", JSONArray().apply { bookmarks.forEach { put(JSONObject().put("t", it.first).put("u", it.second)) } })
        put("scripts", JSONArray(userscripts.map { it.toString() }))
        put("dark", isDark); put("eyecare", isEyeCare); put("noImage", isNoImage); put("adBlock", isAdBlock)
    }.toString(2)

    private fun restoreFromBackupJson(raw: String) {
        val obj = JSONObject(raw)
        obj.optJSONArray("bookmarks")?.let { arr ->
            bookmarks.clear()
            for (i in 0 until arr.length()) arr.getJSONObject(i).let { bookmarks.add(it.getString("t") to it.getString("u")) }
        }
        obj.optJSONArray("scripts")?.let { arr ->
            userscripts.clear()
            for (i in 0 until arr.length()) userscripts.add(JSONObject(arr.getString(i)))
        }
        isDark = obj.optBoolean("dark", isDark)
        isEyeCare = obj.optBoolean("eyecare", isEyeCare)
        isNoImage = obj.optBoolean("noImage", isNoImage)
        isAdBlock = obj.optBoolean("adBlock", isAdBlock)
        saveLocalData()
    }

    private fun loadLocalData() {
        engineIdx = prefs.getInt("eng", 0)
        isDark = prefs.getBoolean("dark", false)
        isEyeCare = prefs.getBoolean("eye", false)
        isNoImage = prefs.getBoolean("noimg", false)
        isAdBlock = prefs.getBoolean("ad", true)
        uaMode = prefs.getInt("ua", 0)

        val bmRaw = prefs.getString("bms", null)
        if (bmRaw == null) {
            bookmarks.addAll(listOf("必应" to "https://cn.bing.com", "维基" to "https://zh.wikipedia.org", "GitHub" to "https://github.com"))
        } else {
            runCatching {
                val arr = JSONArray(bmRaw)
                for (i in 0 until arr.length()) arr.getJSONObject(i).let { bookmarks.add(it.getString("t") to it.getString("u")) }
            }
        }
        runCatching {
            val arr = JSONArray(prefs.getString("his", "[]"))
            for (i in 0 until arr.length()) arr.getJSONObject(i).let { historyList.add(it.getString("t") to it.getString("u")) }
        }
        runCatching {
            val arr = JSONArray(prefs.getString("scr", "[]"))
            for (i in 0 until arr.length()) userscripts.add(arr.getJSONObject(i))
        }
    }

    private fun saveLocalData() {
        prefs.edit().apply {
            putInt("eng", engineIdx); putBoolean("dark", isDark); putBoolean("eye", isEyeCare)
            putBoolean("noimg", isNoImage); putBoolean("ad", isAdBlock); putInt("ua", uaMode)
            putString("bms", JSONArray().apply { bookmarks.forEach { put(JSONObject().put("t", it.first).put("u", it.second)) } }.toString())
            putString("his", JSONArray().apply { historyList.forEach { put(JSONObject().put("t", it.first).put("u", it.second)) } }.toString())
            putString("scr", JSONArray(userscripts).toString())
            apply()
        }
    }

    private fun cleanCacheIfExceeded() {
        val dir = cacheDir ?: return
        val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        if (size > CACHE_LIMIT_BYTES) dir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun hideKeyboard(v: View) {
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
