package moe.lxverify

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var logView: TextView
    private lateinit var engine: LxEngine
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 48, 24, 24)
        }

        val title = TextView(this).apply {
            text = "LX 协议验证\n用 JavaScriptSandbox 跑落雪格式的音源插件"
            textSize = 15f
            setPadding(0, 0, 0, 20)
        }

        val btnLoad = Button(this).apply {
            text = "① 加载插件"
            setOnClickListener { loadPlugin() }
        }
        val btnSearch = Button(this).apply {
            text = "② 调 search"
            setOnClickListener { callAction("search") }
        }
        val btnUrl = Button(this).apply {
            text = "③ 调 musicUrl"
            setOnClickListener { callAction("musicUrl") }
        }

        logView = TextView(this).apply {
            textSize = 11.5f
            setTextIsSelectable(true)
            setPadding(0, 16, 0, 0)
        }

        val scroll = ScrollView(this).apply { addView(logView) }

        root.addView(title)
        root.addView(btnLoad)
        root.addView(btnSearch)
        root.addView(btnUrl)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        engine = LxEngine(this)
        engine.log = { line -> runOnUiThread { append(line) } }
        append("就绪，点①加载插件")
    }

    private fun append(line: String) {
        logView.append("[${fmt.format(Date())}] $line\n")
        val sv = logView.parent as? ScrollView
        sv?.post { sv.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun loadPlugin() {
        append("──────── 加载插件 ────────")
        val js = try {
            assets.open("plugin.js").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            append("读取插件失败: ${e.message}")
            return
        }
        append("插件大小: ${js.length} 字节")
        engine.start(js) { ok, msg ->
            runOnUiThread {
                append(if (ok) "✓ $msg" else "✗ $msg")
            }
        }
    }

    private fun callAction(action: String) {
        if (!engine.inited) {
            append("先点①加载插件")
            return
        }
        val all = engine.sources.keys.toList()
        append("可用音源: ${all.joinToString()}")
        val src = all.firstOrNull() ?: run {
            append("没有可用音源")
            return
        }
        append("本次使用: $src")
        append("──────── 调用 $action ────────")
        val info = if (action == "search") {
            """{"source":"$src","action":"search","info":{"keyword":"天后","page":1,"type":"music"}}"""
        } else {
            """{"source":"$src","action":"musicUrl","info":{"type":"music","musicInfo":{"songmid":"test123","name":"测试歌曲","singer":"测试歌手"}}}"""
        }
        engine.dispatch("request", info) { ret ->
            append("返回: ${ret?.take(600)}")
            when {
                ret == null -> append("✗ 没有拿到返回")
                ret == "__NO_HANDLER__" -> append("✗ 插件没注册 request 处理器")
                ret.startsWith("__ERROR__") -> append("✗ 插件内部报错: ${ret.removePrefix("__ERROR__")}")
                ret == "__PROMISE__" -> append("⚠ 插件返回了 Promise，需要 await 支持")
                else -> append("✓ 桥接链路通")
            }
        }
    }

    override fun onDestroy() {
        engine.destroy()
        super.onDestroy()
    }
}
