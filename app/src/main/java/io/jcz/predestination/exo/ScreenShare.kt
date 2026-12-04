package io.jcz.predestination.exo

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView

/** Receive-only renderer. The trusted, bundled page never navigates or requests a camera. */
@SuppressLint("SetJavaScriptEnabled")
internal class ScreenShare(val activity: TvActivity, val id: String, offer: String,
    val finished: (ScreenShare) -> Unit) {
    val container = android.widget.FrameLayout(activity)
    private val view = WebView(activity)
    var answer = ""
        private set
    private val timeout = Runnable { finished(this) }

    init {
        container.addView(view, android.widget.FrameLayout.LayoutParams(-1, -1))
        view.isFocusable = false
        container.addView(android.view.View(activity).apply {
            setOnClickListener { (container.parent as? ViewGroup)?.performClick() }
        }, android.widget.FrameLayout.LayoutParams(-1, -1))
        view.setBackgroundColor(android.graphics.Color.BLACK)
        view.settings.javaScriptEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.settings.mediaPlaybackRequiresUserGesture = false
        view.addJavascriptInterface(object {
            @JavascriptInterface fun stats(message: String) {
                AppLog.record("TvWebRTC", message.take(512))
            }
            @JavascriptInterface fun offerSdp() = offer
            @JavascriptInterface fun answered(sdp: String) {
                activity.runOnUiThread { answer = sdp }
            }
            @JavascriptInterface fun ended(reason: String) {
                activity.runOnUiThread {
                    AppLog.record("TvScreenShare", reason.take(160))
                    finished(this@ScreenShare)
                }
            }
        }, "Signal")
        val html = activity.assets.open("web/receiver.html").bufferedReader().use { it.readText() }
        val provider = WebView.getCurrentWebViewPackage()
        AppLog.record("TvWebRTC", "Receiver ${android.os.Build.MODEL} WebView=${provider?.versionName}")
        view.loadDataWithBaseURL("https://receiver.invalid/", html, "text/html", "UTF-8", null)
        view.postDelayed(timeout, 25000)
    }

    fun heartbeat() {
        view.removeCallbacks(timeout)
        view.postDelayed(timeout, 150000)
    }

    fun close() {
        view.removeCallbacks(timeout)
        (container.parent as? ViewGroup)?.removeView(container)
        container.removeAllViews()
        view.removeJavascriptInterface("Signal")
        view.destroy()
    }
}
