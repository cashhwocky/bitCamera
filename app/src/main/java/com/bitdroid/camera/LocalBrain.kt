package com.bitdroid.camera

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** One fixed, standard model, verified before loading. All inference stays on device. */
object LocalBrain {
    const val TERMS = "https://ai.google.dev/gemma/terms"
    const val POLICY = "https://ai.google.dev/gemma/prohibited_use_policy"
    private const val MODEL_URL = "https://huggingface.co/MiCkSoftware/Gemma3-1B-IT-LiteRT/resolve/b158a24/gemma3-1b-it-int4.task"
    private const val SHA256 = "e3d981c01aeaaac69a84ffa0d4be13281b3176731063f1bea1c9fe6887bd9dee"
    private val lock = Mutex()
    private var engine: LlmInference? = null
    private fun file(ctx: Context) = File(ctx.filesDir, "vee-gemma-verified-v1.task")
    private fun readyMarker(ctx: Context) = File(ctx.filesDir, "vee-gemma-ready-v2")
    fun hasModel(ctx: Context): Boolean = file(ctx).isFile
    private fun formatMarker(ctx: Context) = File(ctx.filesDir, "vee-prompt-format-v1")
    fun installed(ctx: Context): Boolean = hasModel(ctx) && readyMarker(ctx).isFile
    private fun template(text: String) = "<start_of_turn>user\n" + text + "<end_of_turn>\n<start_of_turn>model\n"
    private fun cleanOutput(raw: String) = raw.substringBefore("<end_of_turn>").substringBefore("<start_of_turn>").trim()
    fun accepted(ctx: Context): Boolean = ctx.getSharedPreferences("vee_model", Context.MODE_PRIVATE).getBoolean("terms_v1", false)
    fun accept(ctx: Context) { ctx.getSharedPreferences("vee_model", Context.MODE_PRIVATE).edit().putBoolean("terms_v1", true).apply() }

    private fun verifyModel(ctx: Context): Boolean {
        if (!hasModel(ctx)) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file(ctx).inputStream().buffered().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == SHA256
    }

    suspend fun download(ctx: Context, progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val scope = this
        lock.withLock {
            check(accepted(ctx)) { "Review the model terms first." }
            if (installed(ctx)) return@withLock
            if (hasModel(ctx)) withContext(Dispatchers.Main) { progress("Checking existing model…") }
            if (!verifyModel(ctx)) {
                file(ctx).delete()
                check(ctx.filesDir.usableSpace > 850_000_000L) { "At least 850 MB free storage is required." }
                val temp = File(ctx.filesDir, "vee-gemma-staging.task")
                val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
                try {
                    conn.connectTimeout = 15000
                    conn.readTimeout = 30000
                    conn.instanceFollowRedirects = true
                    check(conn.responseCode == 200) { "Model server returned HTTP " + conn.responseCode }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    var last = 0L
                    conn.inputStream.use { input ->
                        temp.outputStream().buffered().use { out ->
                            val buf = ByteArray(128 * 1024)
                            while (true) {
                                scope.ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                check(total <= 600_000_000L) { "Unexpected model size." }
                                digest.update(buf, 0, n)
                                out.write(buf, 0, n)
                                if (total - last >= 4_000_000L) {
                                    last = total
                                    withContext(Dispatchers.Main) { progress("Downloading " + total / 1_000_000 + " / 555 MB") }
                                }
                            }
                        }
                    }
                    val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    check(hash == SHA256) { "Model checksum did not match. Please retry." }
                    check(temp.renameTo(file(ctx))) { "Could not save model." }
                } finally {
                    conn.disconnect()
                    temp.delete()
                }
            }
            // A verified model is kept even if inference fails. Retry never needs the network.
            readyMarker(ctx).delete()
            formatMarker(ctx).delete()
            engine?.close()
            engine = null
            var lastError: Throwable? = null
            for (format in listOf("plain", "gemma")) {
                withContext(Dispatchers.Main) { progress("Testing local AI (" + format + ")…") }
                var candidate: LlmInference? = null
                try {
                    val active = open(ctx, file(ctx))
                    candidate = active
                    val probe = "Explain what a tree is in one short sentence."
                    val raw = active.generateResponse(if (format == "gemma") template(probe) else probe)
                    check(cleanOutput(raw).any { it.isLetterOrDigit() }) { "Empty test response." }
                    formatMarker(ctx).writeText(format)
                    readyMarker(ctx).writeText(SHA256)
                    engine = active
                    return@withLock
                } catch (e: kotlinx.coroutines.CancellationException) {
                    candidate?.close()
                    throw e
                } catch (e: Exception) {
                    candidate?.close()
                    lastError = e
                    android.util.Log.w("VeeLocalBrain", "Probe failed: " + format, e)
                }
            }
            throw IllegalStateException("AI test failed. Model saved; tap Retry AI to try again.", lastError)
        }
    }

    private fun open(ctx: Context, model: File): LlmInference {
        require(model.extension == "task") { "MediaPipe model bundle must end in .task" }
        return LlmInference.createFromOptions(ctx.applicationContext,
            LlmInference.LlmInferenceOptions.builder()
                .setModelPath(model.absolutePath)
                .setMaxTokens(1024)
                .setPreferredBackend(LlmInference.Backend.CPU)
                .build())
    }

    suspend fun warm(ctx: Context) = withContext(Dispatchers.IO) {
        if (installed(ctx) && accepted(ctx)) lock.withLock {
            if (engine == null) engine = open(ctx, file(ctx))
        }
    }

    suspend fun answer(ctx: Context, question: String, history: List<Pair<String, String>>, onPartial: (String) -> Unit = {}): String =
        withContext(Dispatchers.IO) {
            lock.withLock {
                check(accepted(ctx) && installed(ctx)) { "Complete bitCamera's intelligence setup first." }
                var llm = engine ?: open(ctx, file(ctx)).also { engine = it }
                val instructions = """
                    You are bitCamera's photography assistant. Use supplied image statistics to suggest exposure, focus and lighting improvements. Do not claim to see the image. Give one concise recommendation.
                """.trimIndent()
                fun cleanTurn(text: String) = text.replace(Regex("<[^>]{1,80}>"), "").trim()
                val prompt = buildString {
                    append(instructions)
                    val recent = history.takeLast(2)
                    if (recent.isNotEmpty()) {
                        append("\n\nConversation so far:\n")
                        recent.forEach { (q, a) ->
                            append("User: ").append(cleanTurn(q).take(180)).append('\n')
                            append("Vee: ").append(cleanTurn(a).take(240)).append('\n')
                        }
                    }
                    append("\nCurrent request: ").append(cleanTurn(question).take(700))
                }
                try {
                    val preferred = runCatching { formatMarker(ctx).readText() }.getOrDefault("plain")
                    val chunks = StringBuilder()
                    val firstPrompt = if (preferred == "gemma") template(prompt) else prompt
                    val raw = llm.generateResponseAsync(firstPrompt) { part, _ ->
                        chunks.append(part)
                        val preview = cleanOutput(chunks.toString())
                        if (!preview.startsWith("ACTION:") && preview.length > 8) onPartial(preview.take(1600))
                    }.get()
                    var answer = cleanOutput(raw).ifBlank { cleanOutput(chunks.toString()) }
                    if (answer.isBlank()) {
                        // Restart the session and try the other prompt convention once.
                        engine = null
                        llm.close()
                        llm = open(ctx, file(ctx)).also { engine = it }
                        val alternate = if (preferred == "gemma") "plain" else "gemma"
                        answer = cleanOutput(llm.generateResponse(if (alternate == "gemma") template(prompt) else prompt))
                        if (answer.isNotBlank()) formatMarker(ctx).writeText(alternate)
                    }
                    answer.take(1600).ifBlank { "I couldn't generate a response. Try asking again." }
                } catch (e: Exception) {
                    engine?.close()
                    engine = null
                    throw e
                }
            }
        }
}
