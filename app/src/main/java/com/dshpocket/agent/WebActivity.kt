package com.dshpocket.agent

import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import com.dshpocket.agent.core.BaseEngine

/**
 * 独立的 DSH Web 页面：照搬 DSH-mobile 的 DshWebActivity，
 * 用纯原生 LinearLayout 承载 WebView，不套 Compose 外壳。
 *
 * 系统浏览器打开同一地址能正常显示、内置壳却黑屏，证明问题在壳本身；
 * 这里完全对齐已验证可用的实现。
 */
class WebActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var rootView: LinearLayout

    /** 状态栏图标跟随浅色背景（白底用深色图标）。 */
    private fun applyStatusBarIcons(light: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(
                if (light) android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
            )
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (light) {
                window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            } else {
                window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            }
        }
    }

    /**
     * 状态栏底色跟随 DSH 页面自己的 theme-color meta（权威色源）。
     * DSH 前端 ThemePresenter.apply() 会把 meta[name=theme-color] 设为
     * getComputedStyle(body).backgroundColor，切主题时实时更新。
     * 这里读 meta 的计算色而非硬编码，深色/浅色都用页面真实背景，图标明暗随之反转。
     * JS 直接返回 r,g,b 数字，Kotlin 用 Color.rgb 组装，避免字符串解析歧义。
     */
    private fun syncStatusBarToPage() {
        val js = """
            (function(){
              function parse(css) {
                var m = css && css.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*(?:,\s*([\d.]+))?/);
                if (!m) return '';
                var a = m[4] === undefined ? 1 : parseFloat(m[4]);
                // 只接受近乎不透明的实际背景；半透明遮罩(0.5)跳过，避免取成纯黑。
                return a > 0.95 ? (m[1] + ',' + m[2] + ',' + m[3]) : '';
              }
              function sample(x, y) {
                var el = document.elementFromPoint(x, y);
                while (el) {
                  var c = parse(getComputedStyle(el).backgroundColor);
                  if (c) return c;
                  el = el.parentElement;
                }
                return '';
              }
              // 取状态栏正下方可见背景：优先左上(图标区、面板打开时为面板色)，再取中心。
              var w = window.innerWidth;
              var pts = [[Math.floor(w/4), 4], [Math.floor(w/2), 4], [Math.floor(w/2), 12]];
              for (var i = 0; i < pts.length; i++) {
                var c = sample(pts[i][0], pts[i][1]);
                if (c) return c;
              }
              // 兜底：DSH 权威 theme-color meta(body 背景)。
              var m = document.querySelector('meta[name="theme-color"]');
              var match = m && m.content && m.content.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/);
              if (match) return match[1] + ',' + match[2] + ',' + match[3];
              return '';
            })()
        """.trimIndent()
        runCatching {
            webView.evaluateJavascript(js) { raw ->
                val value = raw?.trim()?.trim('"')
                val parts = value?.split(',')
                runOnUiThread {
                    if (parts?.size == 3) {
                        val r = parts[0].toIntOrNull()
                        val g = parts[1].toIntOrNull()
                        val b = parts[2].toIntOrNull()
                        if (r != null && g != null && b != null) {
                            val argb = Color.rgb(r, g, b)
                            // Android 15+ 强制边到边，window.statusBarColor 被系统忽略（读回透明）。
                            // 状态栏那条显示的是 root（fitsSystemWindows padding 区）的背景，
                            // 所以给 root 上色即可让状态栏跟随页面主题；WebView 盖住内容区不受影响。
                            if (::rootView.isInitialized) rootView.setBackgroundColor(argb)
                            // 低版本兜底：window.statusBarColor 在 Android 14- 仍有效。
                            window.statusBarColor = argb
                            // 背景亮度低（深色）用浅色图标；亮度高用深色图标。
                            val luminance = 0.299 * r + 0.587 * g + 0.114 * b
                            applyStatusBarIcons(luminance >= 128)
                            return@runOnUiThread
                        }
                    }
                    // 取不到色：回退白底深色图标。
                    if (::rootView.isInitialized) rootView.setBackgroundColor(Color.WHITE)
                    window.statusBarColor = Color.WHITE
                    applyStatusBarIcons(true)
                }
            }
        }
    }

    /** 页面主题变化时通过它回调原生，重新同步状态栏颜色。 */
    private inner class StatusBarBridge {
        @JavascriptInterface
        fun sync() {
            runOnUiThread { syncStatusBarToPage() }
        }
    }

    /**
     * 注入页面：监听 DSH 的 theme-color meta content 变化（切主题时前端会更新它），
     * 同时监听 body 主题属性/style 作兜底。一切换外观就回调原生重取色，
     * 这样在设置页里切浅色/深色/跟随系统，状态栏能实时跟着变。
     */
    private val themeWatchScript = """
        (function () {
          if (window.__pocketThemeWatched) return;
          window.__pocketThemeWatched = true;
          var pending = false;
          function notify() {
            if (pending) return;
            pending = true;
            requestAnimationFrame(function () {
              pending = false;
              try { window.PocketStatusBar && window.PocketStatusBar.sync(); } catch (e) {}
            });
          }
          function fingerprint() {
            var m = document.querySelector('meta[name="theme-color"]');
            var body = document.body;
            // 抽屉/面板开合会改变顶部可见背景，纳入指纹以便开合后重取色。
            var frame = document.querySelector('[data-sidebar-drawer], [data-sidebar-collapsed]');
            var drawer = frame ? (frame.hasAttribute('data-sidebar-collapsed') ?
                          frame.getAttribute('data-sidebar-collapsed') : 'drawer') : '';
            return (m ? m.content : '') + '|' +
                   (body ? body.getAttribute('data-ds-dark-theme') : '') + '|' +
                   (body ? body.className : '') + '|' + drawer;
          }
          function watch() {
            notify();
            var last = fingerprint();
            var obs = new MutationObserver(function () {
              var now = fingerprint();
              if (now !== last) { last = now; notify(); }
            });
            if (document.head) obs.observe(document.head, {
              attributes: true, subtree: true, attributeFilter: ['content']
            });
            if (document.documentElement) obs.observe(document.documentElement, {
              attributes: true, subtree: true,
              attributeFilter: ['data-ds-dark-theme', 'data-sidebar-drawer', 'data-sidebar-collapsed', 'class', 'style']
            });
            if (document.body) obs.observe(document.body, {
              attributes: true, subtree: true,
              attributeFilter: ['data-ds-dark-theme', 'data-sidebar-drawer', 'data-sidebar-collapsed', 'class', 'style']
            });
            // 兜底轮询：面板开合若未触发上面的 observer，也能在 400ms 内跟上。
            setInterval(function () {
              var now = fingerprint();
              if (now !== last) { last = now; notify(); }
            }, 400);
          }
          if (document.body) watch(); else document.addEventListener('DOMContentLoaded', watch);
        })();
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val engine = (application as BaseApp).engine
        val url = intent.getStringExtra(EXTRA_URL) ?: engine.server.status.value.webUrl
        val servicePort = engine.server.status.value.port
        title = getString(R.string.app_name)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = Color.WHITE
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(Color.WHITE)
        }.also { rootView = it }
        // 进度条：不显示（透明度 0），保留结构与 DSH-mobile 一致。
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 4)
            alpha = 0f
            visibility = View.GONE
        }
        // 加载动画覆盖层：网关就绪前盖住 WebView，替代错误页。
        val loadingOverlay = LoadingRingView(this).apply {
            setBackgroundColor(Color.parseColor("#FFFFFF"))
        }
        var mainFrameFailed = false
        var retryScheduled = false
        fun scheduleRetry() {
            if (retryScheduled) return
            retryScheduled = true
            mainFrameFailed = true
            loadingOverlay.visibility = View.VISIBLE
            loadingOverlay.postDelayed({ retryScheduled = false; webView.reload() }, 1500L)
        }
        fun committed() {
            if (!mainFrameFailed) {
                loadingOverlay.visibility = View.GONE
                // 状态栏底色/图标跟随页面实际背景，深浅色随系统切换时保持一致。
                syncStatusBarToPage()
            }
        }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportMultipleWindows(false)
            settings.userAgentString = "${settings.userAgentString} Pocket-Mobile"
            // 页面主题变化时回调原生同步状态栏。
            addJavascriptInterface(StatusBarBridge(), "PocketStatusBar")

            // DSH 鉴权：/?token=xxx → 303 + set-cookie + Location:./ 。
            // WebView 必须保存 cookie，重定向回到的页面才能通过鉴权。
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val uri = request.url
                    val allow = (uri.scheme == "http" || uri.scheme == "https") &&
                        (uri.host == "127.0.0.1" || uri.host == "localhost") &&
                        uri.port == servicePort
                    // 目标 origin 留在 WebView 内跟随 303 重定向，cookie 才能落地。
                    if (allow) return false
                    // 其他所有链接（登录跳转、外部网页、mailto/tel 等）放行到系统应用处理。
                    // 交给系统浏览器/对应 App，失败则忽略，不让页面卡死。
                    return runCatching {
                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                        true
                    }.getOrDefault(true)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    mainFrameFailed = false
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) { committed() }

                override fun onPageFinished(view: WebView?, url: String?) {
                    committed()
                    // 注入主题变化监听器：页面内切外观时实时同步状态栏。
                    view?.evaluateJavascript(themeWatchScript, null)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true) scheduleRetry()
                }
            }
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progress.progress = newProgress
                }
            }
        }

        val content = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        content.addView(
            webView,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        content.addView(
            loadingOverlay,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(progress)
        root.addView(content)
        setContentView(root)
        webView.loadUrl(url)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "url"
    }
}
