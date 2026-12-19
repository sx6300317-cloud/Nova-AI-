package ai.nova.app

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig

/** Offline AI that can also look at a picture (Gemma on the phone, LiteRT-LM). */
class LiteVision(private val ctx: Context) {
    private var engine: Engine? = null
    private var loaded: String? = null

    @Synchronized
    fun generate(modelPath: String, imagePath: String?, system: String, prompt: String): String {
        if (engine == null || loaded != modelPath) {
            close()
            val cfg = EngineConfig(
                modelPath = modelPath,
                backend = Backend.CPU(),
                visionBackend = Backend.CPU(),
                cacheDir = ctx.cacheDir.path
            )
            val e = Engine(cfg)
            e.initialize()
            engine = e
            loaded = modelPath
        }
        val conv = engine!!.createConversation(ConversationConfig(systemInstruction = Contents.of(system)))
        try {
            val parts = if (imagePath != null) Contents.of(Content.ImageFile(imagePath), Content.Text(prompt)) else Contents.of(Content.Text(prompt))
            return textOf(conv.sendMessage(parts))
        } finally {
            try { conv.close() } catch (ignored: Throwable) { }
        }
    }

    @Synchronized
    fun close() {
        try { engine?.close() } catch (ignored: Throwable) { }
        engine = null
        loaded = null
    }

    /** Reads the reply text whatever the library version calls it. */
    private fun textOf(m: Any): String {
        fun call(o: Any, name: String): Any? = try { o.javaClass.getMethod(name).invoke(o) } catch (e: Throwable) { null }
        call(m, "getText")?.let { return it.toString() }
        val c = call(m, "getContents")
        val inner = c?.let { call(it, "getContents") ?: it }
        if (inner is Iterable<*>) {
            val sb = StringBuilder()
            for (x in inner) { if (x != null) sb.append(call(x, "getText")?.toString() ?: "") }
            if (sb.isNotEmpty()) return sb.toString()
        }
        return m.toString()
    }
}
