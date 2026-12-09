package moe.lxverify

import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface
import androidx.javascriptengine.JavaScriptSandbox
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * LX 插件引擎：用 androidx.javascriptengine 执行落雪格式（globalThis.lx）的音源脚本。
 *
 * 桥接模型：
 *   JS 侧 lx.send()    → AndroidBridge.onSend()    → 交给宿主（拿到 inited / 结果）
 *   JS 侧 lx.request() → AndroidBridge.onRequest() → OkHttp 发出去 → __lxReqDone 回填
 *   宿主主动调 handler → __lxDispatch(name, json)
 */
class LxEngine(private val context: Context) {

    var log: (String) -> Unit = { Log.d("LxEngine", it) }

    private var sandbox: JavaScriptSandbox? = null
    private var jsContext: androidx.javascriptengine.JavaScriptIsolate? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** 插件声明支持的音源，key 是 source 名 */
    @Volatile
    var sources: MutableMap<String, SourceInfo> = mutableMapOf()

    @Volatile
    var inited: Boolean = false

    data class SourceInfo(val name: String, val qualitys: List<String>, val actions: List<String>)

    /** 最近一次请求的状态，用来确认桥接是否工作 */
    @Volatile
    var lastRequestInfo: String = ""

    private fun glue(): String = """
(function(){
  if (globalThis.lx) return;
  var reqSeq = 0;
  var pendingReq = {};
  var handlers = {};

  globalThis.lx = {
    version: '2.0.0',
    env: 'mobile',
    EVENT_NAMES: {
      request: 'request',
      inited: 'inited',
      updateAlert: 'updateAlert'
    },
    currentScriptInfo: { name: 'verify', version: '1.0', rawScript: '' },
    on: function(name, fn) { handlers[name] = fn; },
    send: function(name, data) {
      try {
        AndroidBridge.onSend(name, JSON.stringify(data === undefined ? null : data));
      } catch(e) {}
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

  globalThis.__lxDispatch = function(name, dataJson) {
    var fn = handlers[name];
    if (typeof fn !== 'function') return '__NO_HANDLER__';
    try {
      var data = dataJson ? JSON.parse(dataJson) : null;
      var ret = fn(data);
      if (ret && typeof ret.then === 'function') return '__ASYNC__';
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
})();
""".trimIndent()

    inner class Bridge {
        @JavascriptInterface
        fun onSend(name: String?, data: String?) {
            log("← send($name): ${data?.take(300)}")
            if (name == "inited") {
                parseInited(data)
            }
        }

        @JavascriptInterface
        fun onRequest(id: String?, url: String?, optionsJson: String?) {
            val reqId = id ?: return
            val target = url ?: return
            lastRequestInfo = "请求 $target"
            log("← request($target)")
            Thread {
                try {
                    val opt = optionsJson ?: "{}"
                    val method = Regex("\"method\"\\s*:\\s*\"(\\w+)\"")
                        .find(opt)?.groupValues?.get(1) ?: "GET"
                    val bodyText = Regex("\"body\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                        .find(opt)?.groupValues?.get(1)?.replace("\\n", "\n")?.replace("\\\"", "\"")
                    val rb = if (method.equals("POST", true) && bodyText != null)
                        bodyText.toRequestBody(null) else null
                    val req = Request.Builder().url(target).method(method.uppercase(), rb).build()
                    http.newCall(req).execute().use { resp ->
                        val body = resp.body?.string() ?: ""
                        evaluate("__lxReqDone(${quote(reqId)}, '', ${quote(body)})")
                    }
                } catch (e: Exception) {
                    evaluate("__lxReqDone(${quote(reqId)}, ${quote(e.message ?: "error")}, '')")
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

    fun evaluate(script: String): String? {
        return try {
            jsContext?.evaluateJavaScriptAsync(script)?.get()
        } catch (e: Exception) {
            log("evaluate 失败: ${e.message}")
            null
        }
    }

    fun start(pluginJs: String, onDone: (Boolean, String) -> Unit) {
        Thread {
            try {
                log("创建 JavaScriptSandbox…")
                val sb = JavaScriptSandbox.createConnectedInstanceAsync(context).get()
                sandbox = sb
                val ctx = sb.createContext().get()
                jsContext = ctx
                log("沙箱就绪，注入桥接…")

                ctx.addJavascriptInterface(Bridge(), "AndroidBridge")
                evaluate(glue())
                log("胶水注入完成，加载插件…")

                ctx.evaluateJavaScriptAsync(pluginJs).get()
                log("插件已执行")

                Thread.sleep(800)
                if (!inited) {
                    onDone(false, "插件没有发 inited，可能是协议没对上")
                } else {
                    onDone(true, "插件已注册 ${sources.size} 个音源: ${sources.keys.joinToString()}")
                }
            } catch (e: Throwable) {
                log("启动失败: ${e.javaClass.simpleName}: ${e.message}")
                onDone(false, "${e.javaClass.simpleName}: ${e.message}")
            }
        }.start()
    }

    private fun parseInited(data: String?) {
        if (data == null) return
        try {
            val json = org.json.JSONObject(data)
            val srcObj = json.optJSONObject("sources") ?: return
            val map = mutableMapOf<String, SourceInfo>()
            for (key in srcObj.keys()) {
                val s = srcObj.optJSONObject(key) ?: continue
                val qs = s.optJSONArray("qualitys")
                val acts = s.optJSONArray("actions")
                map[key] = SourceInfo(
                    name = s.optString("name", key),
                    qualitys = if (qs != null) (0 until qs.length()).map { qs.optString(it) } else emptyList(),
                    actions = if (acts != null) (0 until acts.length()).map { acts.optString(it) } else emptyList()
                )
            }
            sources = map
            inited = true
            log("✓ 解析到音源: $map")
        } catch (e: Exception) {
            log("解析 inited 失败: ${e.message}")
        }
    }

    /** 主动调用插件注册的 handler */
    fun dispatch(name: String, dataJson: String): String? {
        return evaluate("__lxDispatch(${quote(name)}, ${quote(dataJson)})")
    }

    fun destroy() {
        try { jsContext?.close() } catch (_: Exception) { }
        try { sandbox?.close() } catch (_: Exception) { }
        jsContext = null
        sandbox = null
    }
}
