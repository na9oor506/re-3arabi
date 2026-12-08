package com.animeblkom

import android.R
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
data class SolverResult(val finalUrl: String, val cookies: String?)

object CloudflareSolver {
    private const val TAG = "CF_Cookie_Hunter_Hidden"

    suspend fun solve(activity: Activity?, initialUrl: String, userAgent: String): SolverResult? {
        return suspendCoroutine { continuation ->
            Log.d(TAG, "ðŸ•µï¸ Ø¨Ø¯Ø¡ Ø±Ø­Ù„Ø© ØµÙŠØ¯ Ø§Ù„ÙƒÙˆÙƒÙŠØ² Ù„Ù„Ø±Ø§Ø¨Ø·: $initialUrl (ÙÙŠ Ø§Ù„Ø®Ù„ÙÙŠØ©)")

            if (activity == null || activity.isFinishing) {
                Log.e(TAG, "Activity ØºÙŠØ± Ù…ØªØ§Ø­.")
                continuation.resume(null)
                return@suspendCoroutine
            }

            Handler(Looper.getMainLooper()).post {
                val rootView = activity.findViewById<ViewGroup>(R.id.content) ?: run {
                    continuation.resume(null)
                    return@post
                }

                val webView = WebView(activity)
                webView.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                webView.alpha = 0.01f // Ø´ÙØ§ÙÙŠØ© Ø´Ø¨Ù‡ ÙƒØ§Ù…Ù„Ø© Ù„ØªØ¬Ù†Ø¨ ÙƒØ´Ù Ø§Ù„Ø±ÙˆØ¨ÙˆØªØ§Øª
                webView.translationX = 10000f // Ø¥Ø²Ø§Ø­Ø© Ø§Ù„Ù†Ø§ÙØ°Ø© Ø®Ø§Ø±Ø¬ Ø§Ù„Ø´Ø§Ø´Ø© ØªÙ…Ø§Ù…Ø§Ù‹
                webView.translationY = 10000f
                webView.isFocusable = false // Ù…Ù†Ø¹ Ø§Ù„ØªÙØ§Ø¹Ù„
                webView.isFocusableInTouchMode = false
                webView.isClickable = false

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    this.userAgentString = userAgent
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(webView, true)

                var isSolved = false
                var isProcessingClick = false
                val pollingHandler = Handler(Looper.getMainLooper())

                fun finishSuccess(finalUrl: String, reason: String = "ØºÙŠØ± Ù…Ø¹Ø±ÙˆÙ") {
                    if (!isSolved) {
                        isSolved = true
                        Log.i(TAG, "Ø¥ØºÙ„Ø§Ù‚ Ø§Ù„Ù…Ø®ÙÙŠ | Ø§Ù„Ø³Ø¨Ø¨: $reason | Ø§Ù„Ø±Ø§Ø¨Ø· Ø§Ù„Ù†Ù‡Ø§Ø¦ÙŠ: $finalUrl")

                        cookieManager.flush()
                        val finalCookies = cookieManager.getCookie(finalUrl)
                        if (!finalCookies.isNullOrEmpty()) {
                            Log.w(TAG, "ðŸª ØªÙ… ØµÙŠØ¯ Ø§Ù„ÙƒÙˆÙƒÙŠØ² Ø¨Ù†Ø¬Ø§Ø­ ÙÙŠ Ø§Ù„Ø®Ù„ÙÙŠØ©: $finalCookies")
                        } else {
                            Log.e(TAG, "âš ï¸ Ø§Ù†ØªÙ‡Øª Ø§Ù„Ø¹Ù…Ù„ÙŠØ© ÙˆÙ„Ù… ÙŠØªÙ… Ø§Ù„Ø¹Ø«ÙˆØ± Ø¹Ù„Ù‰ Ø£ÙŠ ÙƒÙˆÙƒÙŠØ²!")
                        }

                        try {
                            pollingHandler.removeCallbacksAndMessages(null)
                            rootView.removeView(webView)
                            webView.destroy()
                        } catch (e: Exception) {}
                        continuation.resume(SolverResult(finalUrl, finalCookies))
                    }
                }
                pollingHandler.postDelayed({
                    finishSuccess(webView.url ?: initialUrl, "Timeout - 60s")
                }, 60000)
                fun simulateRealTouch(view: WebView, cssX: Float, cssY: Float) {
                    val density = activity.resources.displayMetrics.density
                    val realX = cssX * density
                    val realY = cssY * density
                    val downTime = SystemClock.uptimeMillis()
                    val eventTime = SystemClock.uptimeMillis() + 50
                    val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, realX, realY, 0)
                    view.dispatchTouchEvent(downEvent)
                    view.postDelayed({
                        val upEvent = MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_UP, realX, realY, 0)
                        view.dispatchTouchEvent(upEvent)
                        downEvent.recycle()
                        upEvent.recycle()
                    }, 50)
                }

                val targetCssPath = "html > body > div:nth-of-type(1) > div > div:nth-of-type(2) > div"

                fun startPolling() {
                    val runnable = object : Runnable {
                        override fun run() {
                            if (isSolved || isProcessingClick) {
                                pollingHandler.postDelayed(this, 2000)
                                return
                            }

                            val jsGetCoords = """
                                (function(){
                                    try{
                                        var box = document.querySelector("$targetCssPath");
                                        if(!box) return "NO_BOX";
                                        var r = box.getBoundingClientRect();
                                        if(r.width === 0 && r.height === 0) return "NO_BOX";
                                        var size = Math.min(36, Math.max(18, Math.round(r.height * 0.55)));
                                        var margin = Math.round(Math.max(8, r.width * 0.03));
                                        var centerY = r.top + (r.height / 2);
                                        var rightSideX = r.right - (size / 2) - margin;
                                        var leftSideX = r.left + (size / 2) + margin;
                                        return rightSideX + "," + centerY + "|" + leftSideX + "," + centerY;
                                    }catch(e){ return "ERROR"; }
                                })();
                            """.trimIndent()

                            webView.evaluateJavascript(jsGetCoords) { res ->
                                try {
                                    val clean = res?.removeSurrounding("\"")
                                    if (clean != null && clean.contains("|")) {
                                        Log.d(TAG, "ðŸ¤– Ø¬Ø§Ø±ÙŠ Ø§Ù„Ù†Ù‚Ø± Ø§Ù„ØªÙ„Ù‚Ø§Ø¦ÙŠ ÙÙŠ Ø§Ù„Ø®Ù„ÙÙŠØ©...")
                                        isProcessingClick = true
                                        val sides = clean.split("|")
                                        val (rx, ry) = sides[0].split(",").map { it.toFloatOrNull() }
                                        val (lx, ly) = sides[1].split(",").map { it.toFloatOrNull() }
                                        if (rx != null && ry != null && lx != null && ly != null) {
                                            simulateRealTouch(webView, rx, ry)
                                            pollingHandler.postDelayed({
                                                simulateRealTouch(webView, lx, ly)
                                                pollingHandler.postDelayed({ isProcessingClick = false }, 3000)
                                            }, 250)
                                        } else { isProcessingClick = false }
                                    }
                                } catch (e: Exception) { isProcessingClick = false }
                            }
                            pollingHandler.postDelayed(this, 2000)
                        }
                    }
                    pollingHandler.post(runnable)
                }
                fun checkBypassSuccess() {
                    if (isSolved) return

                    val currentLiveUrl = webView.url ?: initialUrl
                    val currentCookies = cookieManager.getCookie(currentLiveUrl)

                    if (currentCookies != null && currentCookies.contains("cf_clearance")) {
                        finishSuccess(currentLiveUrl, "ØªÙ… ØµÙŠØ¯ Ø§Ù„ÙƒÙˆÙƒÙŠØ² Ø¨Ù†Ø¬Ø§Ø­")
                        return
                    }

                    pollingHandler.postDelayed({ checkBypassSuccess() }, 500)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (url != null && url != initialUrl) {
                            Log.w(TAG, "ðŸ”„ Ø¥Ø¹Ø§Ø¯Ø© ØªÙˆØ¬ÙŠÙ‡ ÙÙŠ Ø§Ù„Ø®Ù„ÙÙŠØ© Ø¥Ù„Ù‰: $url")
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        isProcessingClick = false
                        startPolling() // Ø¨Ø¯Ø¡ Ù…Ø­Ø§ÙˆÙ„Ø© Ø§Ù„Ù†Ù‚Ø±
                        checkBypassSuccess() // Ø¨Ø¯Ø¡ Ù…Ø±Ø§Ù‚Ø¨Ø© Ø§Ù„ÙƒÙˆÙƒÙŠØ²
                    }
                }
                rootView.addView(webView)
                webView.loadUrl(initialUrl)
            }
        }
    }
}

