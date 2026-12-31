package com.stuassistant.app.nativeapp

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** A one-time, local-only reader for the previous Capacitor origin. No page UI uses it. */
@SuppressLint("SetJavaScriptEnabled")
fun migrateLegacyStorage(context: ComponentActivity, store: NativeStore, finished: () -> Unit) {
    if (store.legacyMigrationDone()) {
        finished()
        return
    }
    if (!File(context.applicationInfo.dataDir, "app_webview").exists()) {
        store.importLegacy(JSONObject())
        finished()
        return
    }

    // A missing/disabled WebView must not trap an upgrade behind the launch screen.
    // Only a successful import records the migration, so a later launch can retry.
    val web = try {
        WebView(context)
    } catch (_: RuntimeException) {
        finished()
        return
    }
    val handler = Handler(Looper.getMainLooper())
    var closed = false
    lateinit var timeout: Runnable
    lateinit var observer: LifecycleEventObserver
    fun close(deliver: Boolean = true) {
        if (closed) return
        closed = true
        handler.removeCallbacks(timeout)
        context.lifecycle.removeObserver(observer)
        runCatching { web.stopLoading() }
        runCatching { web.destroy() }
        if (deliver) finished()
    }
    timeout = Runnable { close() }
    observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) close(deliver = false)
    }
    context.lifecycle.addObserver(observer)
    try {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (closed) return
                try {
                    view.evaluateJavascript("""(function(){var out={};for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);if(k==='stu.api'||k==='stu.token'||k==='stu.account'||k==='stu.theme'||k==='stu.palette'||k==='stu.haptics.strength'||k==='stu.haptics'||k==='stu.update.skip'||k.indexOf('stu.school:')===0||k.indexOf('stu.done.v2:')===0){out[k]=localStorage.getItem(k);}}return JSON.stringify(out);})()""") { raw ->
                        if (!closed) {
                            runCatching {
                                val text = JSONTokener(raw).nextValue()
                                require(text is String)
                                store.importLegacy(JSONObject(text))
                            }
                            close()
                        }
                    }
                } catch (_: RuntimeException) {
                    close()
                }
            }
        }
        handler.postDelayed(timeout, 6000)
        web.loadDataWithBaseURL("https://localhost/", "<html><body></body></html>", "text/html", "UTF-8", null)
    } catch (_: RuntimeException) {
        close()
    }
}
