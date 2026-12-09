package moe.lxverify

import android.annotation.SuppressLint
import android.app.Activity
import android.util.Log
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * LX 插件引擎（WebView 方案）。
 *
 * 为什么不用 androidx.javascriptengine：
 *   它的 JavaScriptIsolate 只有 evaluateJavaScriptAsync，没有 addJavascriptInterface，
 *   JS 无法回调 Java，而落雪插件必须能回调（lx.request / lx.send）。
 *
 * WebView 方案：
 *   addJavascriptInterface 提供 AndroidBridge，evaluateJavascript 双向调用，
 *   并且 WebView 的 JS 引擎支持 ES6+（解构、箭头函数、Promise），插件语法能直接用。
 */
class LxEngine(private val activity: Activity) {

    var log: (String) -> Unit = { Log.d("LxEngine", it) }

    private var web: WebView? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile var sources: MutableMap<String, List<String>> = mutableMapOf()
    @Volatile var inited = false
    @Volatile var ready = false

    private fun glue(): String = """
(function(){
  if (globalThis.lx) return;
  var reqSeq = 0;
  var pendingReq = {};
  var handlers = {};

  globalThis.lx = {
    version: '2.0.0',
    env: 'mobile',
    EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
    currentScriptInfo: { name: 'verify', version: '1.0', rawScript: '' },
    on: function(name, fn) { handlers[name] = fn; },
    send: function(name, data) {
      try { AndroidBridge.onSend(name, JSON.stringify(data === undefined ? null : data)); } catch(e) {}
    },
    request: function(url, options, callback) {
      var id = 'r' + (++reqSeq);
      pendingReq[id] = callback;
      try {
        AndroidBridge.onRequest(id, String(url), JSON.stringify(options || {}));
      } catch(e) {
        delete pendingReq[id];
        callback(new Error('bridge:' + e), null);
      }
    },
    utils: {
      buffer: {
        from: function(v) { return v; },
        bufToString: function(b) { return typeof b === 'string' ? b : String(b); }
      }
    }
  };

  globalThis.__lxDispatch = function(name, dataJson, token) {
    var fn = handlers[name];
    if (typeof fn !== 'function') return '__NO_HANDLER__';
    try {
      var data = dataJson ? JSON.parse(dataJson) : null;
      var ret = fn(data);
      if (ret && typeof ret.then === 'function') {
        // 真实音源基本都是 async 函数，结果必须异步回传
        ret.then(function(v) {
          try { AndroidBridge.onAsyncResult(token, '', JSON.stringify(v === undefined ? null : v)); } catch(e) {}
        }).catch(function(e) {
          var msg = (e && e.message) ? e.message : String(e);
          try { AndroidBridge.onAsyncResult(token, msg, ''); } catch(e2) {}
        });
        return '__ASYNC__';
      }
      return JSON.stringify(ret === undefined ? null : ret);
    } catch(e) {
      return '__ERROR__' + String(e);
    }
  };

  globalThis.__lxReqDone = function(id, errMsg, body) {
    var cb = pendingReq[id];
    if (!cb) return;
    delete pendingReq[id];
    if (errMsg) cb(new Error(errMsg), null);
    else cb(null, { statusCode: 200, body: body, headers: {} });
  };

  globalThis.__lxReady = true;
})();
""".trimIndent()

    inner class Bridge {
        @JavascriptInterface
        fun onSend(name: String?, data: String?) {
            log("← send($name) ${data?.take(200) ?: ""}")
            if (name == "inited") parseInited(data)
        }

        @JavascriptInterface
        fun onAsyncResult(token: String?, err: String?, data: String?) {
            val cb = pendingDispatch.remove(token) ?: return
            log("← async ${data?.take(300) ?: ("错误: " + err)}")
            activity.runOnUiThread {
                if (!err.isNullOrEmpty()) cb("__ERROR__$err") else cb(data)
            }
        }

        @JavascriptInterface
        fun onRequest(id: String?, url: String?, optionsJson: String?) {
            val reqId = id ?: return
            val target = url ?: return
            log("← request $target")
            Thread {
                try {
                    val opt = optionsJson ?: "{}"
                    val method = Regex("\"method\"\\s*:\\s*\"(\\w+)\"")
                        .find(opt)?.groupValues?.get(1) ?: "GET"
                    val bodyText = Regex("\"body\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                        .find(opt)?.groupValues?.get(1)
                    val rb = if (method.equals("POST", true) && bodyText != null)
                        bodyText.replace("\\n", "\n").toRequestBody(null) else null
                    val req = Request.Builder().url(target).method(method.uppercase(), rb).build()
                    http.newCall(req).execute().use { resp ->
                        val body = resp.body?.string() ?: ""
                        eval("__lxReqDone(${quote(reqId)}, '', ${quote(body)})", null)
                    }
                } catch (e: Exception) {
                    eval("__lxReqDone(${quote(reqId)}, ${quote(e.message ?: "err")}, '')", null)
                }
            }.start()
        }
    }

    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append("\"").toString()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun prepare() {
        if (web != null) return
        val w = WebView(activity)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.allowFileAccess = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.setBackgroundColor(0)
        w.addJavascriptInterface(Bridge(), "AndroidBridge")
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                ready = true
                log("WebView 就绪")
            }
        }
        // 放进布局但不可见，保证 JS 正常运行
        val lp = ViewGroup.LayoutParams(1, 1)
        activity.addContentView(w, lp)
        w.loadDataWithBaseURL(null, "<!doctype html><html><body></body></html>", "text/html", "utf-8", null)
        web = w
    }

    private fun eval(script: String, cb: ValueCallback<String>?) {
        activity.runOnUiThread {
            try { web?.evaluateJavascript(script, cb) } catch (e: Exception) { log("eval 失败: ${e.message}") }
        }
    }

    fun start(pluginJs: String, onDone: (Boolean, String) -> Unit) {
        prepare()
        // 等 WebView 就绪
        Thread {
            var waited = 0
            while (!ready && waited < 8000) { Thread.sleep(200); waited += 200 }
            if (!ready) { activity.runOnUiThread { onDone(false, "WebView 没起来") }; return@Thread }

            eval(glue()) {
                eval(pluginJs) {
                    Thread {
                        Thread.sleep(900)
                        activity.runOnUiThread {
                            if (inited) onDone(true, "插件注册了 ${sources.size} 个音源: ${sources.keys.joinToString()}")
                            else onDone(false, "插件没有发 inited，协议可能没对上")
                        }
                    }.start()
                }
            }
        }.start()
    }

    private fun parseInited(data: String?) {
        if (data == null) return
        try {
            val json = JSONObject(data)
            val srcObj = json.optJSONObject("sources") ?: return
            val map = mutableMapOf<String, List<String>>()
            for (key in srcObj.keys()) {
                val s = srcObj.optJSONObject(key) ?: continue
                val qs = s.optJSONArray("qualitys")
                map[key] = if (qs != null) (0 until qs.length()).map { qs.optString(it) } else emptyList()
            }
            sources = map
            inited = true
            log("✓ 音源: ${map.keys.joinToString()}")
        } catch (e: Exception) {
            log("解析 inited 失败: ${e.message}")
        }
    }

    private val pendingDispatch = java.util.concurrent.ConcurrentHashMap<String, (String?) -> Unit>()
    private var dispatchSeq = 0

    /** 派发给插件；同步结果直接回，Promise 结果走 onAsyncResult */
    fun dispatch(name: String, dataJson: String, cb: (String?) -> Unit) {
        val token = "t" + (++dispatchSeq)
        pendingDispatch[token] = cb
        eval("__lxDispatch(${quote(name)}, ${quote(dataJson)}, ${quote(token)})") { ret ->
            val clean = ret?.removeSurrounding("\"")?.replace("\\\"", "\"")?.replace("\\\\", "\\")
            if (clean == "__ASYNC__") return@eval   // 等 onAsyncResult 回调
            pendingDispatch.remove(token)?.invoke(clean)
        }
    }

    fun destroy() {
        activity.runOnUiThread {
            try {
                web?.removeJavascriptInterface("AndroidBridge")
                (web?.parent as? ViewGroup)?.removeView(web)
                web?.destroy()
            } catch (_: Exception) { }
            web = null
        }
    }
}
