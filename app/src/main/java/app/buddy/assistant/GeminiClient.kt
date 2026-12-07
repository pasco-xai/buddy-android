package app.buddy.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object GeminiClient {
    private const val TAG = "GeminiClient"

    const val MODEL_HYDROGEN = "gemini-4-hydrogen"
    const val MODEL_FLASH_LITE = "gemini-3.5-flash-lite"
    const val MODEL_FLASH = "gemini-3.8-flash"
    const val MODEL_ARGON = "gemini-4-argon"

    private const val PRIMARY_TIMEOUT_MS = 25_000L
    private const val FALLBACK_TIMEOUT_MS = 35_000L
    private const val MAX_INLINE_IMAGE_SIDE = 1536
    private const val MAX_TEXT_FILE_BYTES = 256 * 1024

    private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
    private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
    private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
        "unavailable",
        "overloaded",
        "high demand",
        "resource exhausted",
        "resource_exhausted",
        "quota",
        "rate limit",
        "too many requests",
        "deadline exceeded",
    )

    private val SYSTEM_PROMPT = content {
        text(
            "You are Buddy, a helpful, concise, and accurate AI assistant inside an Android app. " +
                "Format answers cleanly in Markdown."
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val primaryModel: GenerativeModel by lazy {
        // gemini-4-hydrogen defaults to HIGH and rejects MINIMAL with HTTP 400; LOW keeps latency low safely.
        createModel(MODEL_HYDROGEN, ThinkingLevel.LOW)
    }

    private val fallbackModel: GenerativeModel by lazy {
        createModel(MODEL_FLASH_LITE, ThinkingLevel.MINIMAL)
    }

    interface Callback {
        fun onDelta(delta: String, modelUsed: String)
        fun onComplete(fullText: String, modelUsed: String)
        fun onError(message: String)
    }

    @JvmStatic
    fun modelsTable(): Array<Array<String>> = arrayOf(
        arrayOf("", "Default", ""),
        arrayOf(MODEL_HYDROGEN, "Gemini 4 Hydrogen", "low,medium,high"),
        arrayOf(MODEL_FLASH_LITE, "Gemini 3.5 Flash-Lite", "low,medium,high"),
        arrayOf(MODEL_FLASH, "Gemini 3.8 Flash", "low,medium,high"),
        arrayOf(MODEL_ARGON, "Gemini 4 Argon", "low,medium,high"),
    )

    @JvmStatic
    fun cancel(sessionId: String?) {
        if (sessionId == null) return
        activeJobs.remove(sessionId)?.cancel()
    }

    @JvmStatic
    @JvmName("send")
    internal fun send(
        context: Context,
        sessionId: String,
        historyMessages: List<Sessions.Msg>,
        prompt: String,
        files: List<String>?,
        modelOverride: String?,
        effort: String?,
        callback: Callback
    ) {
        val app = context.applicationContext
        if (FirebaseApp.getApps(app).isEmpty()) {
            AppCheckSetup.configureAppCheck(app, null)
        }
        cancel(sessionId)

        val chosenModel = modelOverride?.trim().orEmpty()
        val chosenEffort = effort?.trim().orEmpty().lowercase(Locale.ROOT)
        val snapshot = historyMessages.map { HistoryEntry(it.kind, it.text, ArrayList(it.files)) }
        val currentFiles = files?.let { ArrayList(it) } ?: emptyList()

        val job = scope.launch {
            try {
                val history = buildHistory(app, snapshot)
                val userMessage = buildUserContent(app, prompt, currentFiles)
                var streamedText = ""

                val pair = selectModels(chosenModel, chosenEffort)
                val usedModelName = runWithFallback(
                    primary = pair.first,
                    primaryName = pair.second,
                    fallback = pair.third,
                    fallbackName = pair.fourth
                ) { model, activeName ->
                    val chat = model.startChat(history = history)
                    val acc = StringBuilder()
                    var failedThisAttempt = false
                    try {
                        chat.sendMessageStream(userMessage).collect { chunk ->
                            val delta = chunk.text
                            if (!delta.isNullOrEmpty()) {
                                acc.append(delta)
                                streamedText = acc.toString()
                                main.post { callback.onDelta(delta, activeName) }
                            }
                        }
                    } catch (e: Exception) {
                        failedThisAttempt = true
                        throw e
                    } finally {
                        if (failedThisAttempt && acc.isNotEmpty()) {
                            // Ensure streamed state isn't treated as completed output before fallback
                            streamedText = ""
                        }
                    }
                    acc.toString() to activeName
                }

                val finalText = usedModelName.first
                val modelId = usedModelName.second
                if (finalText.isBlank()) {
                    main.post { callback.onError("Gemini returned an empty response.") }
                } else {
                    main.post { callback.onComplete(finalText, modelId) }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Gemini request timed out after failover", e)
                main.post { callback.onError("Gemini request timed out. Please try again.") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Gemini generation failed", e)
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Gemini request failed."
                main.post { callback.onError(msg) }
            } finally {
                activeJobs.remove(sessionId)
            }
        }
        activeJobs[sessionId] = job
    }

    private data class HistoryEntry(val kind: Bubble.Kind, val text: String, val files: List<String>)

    private data class ModelPlan(
        val first: GenerativeModel,
        val second: String,
        val third: GenerativeModel?,
        val fourth: String?
    )

    private fun selectModels(chosenModel: String, effort: String): ModelPlan {
        val targetName = if (chosenModel.isEmpty()) MODEL_HYDROGEN else chosenModel
        val level = resolveThinkingLevel(targetName, effort)

        // Default fast path reuses lazy primaryModel / fallbackModel directly.
        if (targetName == MODEL_HYDROGEN && level == ThinkingLevel.LOW) {
            return ModelPlan(primaryModel, MODEL_HYDROGEN, fallbackModel, MODEL_FLASH_LITE)
        }
        if (targetName == MODEL_FLASH_LITE) {
            val model = if (level == ThinkingLevel.MINIMAL) fallbackModel else createModel(MODEL_FLASH_LITE, level)
            return ModelPlan(model, MODEL_FLASH_LITE, null, null)
        }
        val selected = createModel(targetName, level)
        val fb = if (effort.isEmpty()) fallbackModel else createModel(MODEL_FLASH_LITE, ThinkingLevel.MINIMAL)
        return ModelPlan(selected, targetName, fb, MODEL_FLASH_LITE)
    }

    private fun resolveThinkingLevel(modelName: String, effort: String): ThinkingLevel {
        val normalized = effort.lowercase(Locale.ROOT)
        // NEVER set ThinkingLevel.MINIMAL on gemini-4-hydrogen, gemini-3.8-flash, or gemini-4-argon (HTTP 400).
        if (modelName == MODEL_FLASH_LITE) {
            return when (normalized) {
                "low" -> ThinkingLevel.LOW
                "medium" -> ThinkingLevel.MEDIUM
                "high" -> ThinkingLevel.HIGH
                else -> ThinkingLevel.MINIMAL
            }
        }
        return when (normalized) {
            "medium" -> ThinkingLevel.MEDIUM
            "high" -> ThinkingLevel.HIGH
            else -> ThinkingLevel.LOW
        }
    }

    private fun createModel(modelName: String, level: ThinkingLevel): GenerativeModel {
        return Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = SYSTEM_PROMPT
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase(Locale.ROOT)
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        primaryName: String,
        fallback: GenerativeModel?,
        fallbackName: String?,
        block: suspend (GenerativeModel, String) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary, primaryName) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            if (fallback == null || fallbackName == null) throw e
            Log.w(TAG, "$primaryName timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back to $fallbackName", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (fallback == null || fallbackName == null || !isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "$primaryName hit transient error; falling back to $fallbackName", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback, fallbackName) }
    }

    private fun buildHistory(context: Context, entries: List<HistoryEntry>): List<Content> {
        // Keep only alternating user / model turns suitable for startChat(history)
        val raw = mutableListOf<Pair<String, Content>>()
        for (entry in entries) {
            if (entry.kind == Bubble.Kind.USER) {
                val c = buildRoleContent(context, "user", entry.text, entry.files)
                raw.add("user" to c)
            } else if (entry.kind == Bubble.Kind.BUDDY && entry.text.isNotBlank()) {
                val c = content("model") { text(entry.text) }
                raw.add("model" to c)
            }
        }
        // History sent to startChat must start with "user" and end with "model" since sendMessageStream sends a "user" turn.
        while (raw.isNotEmpty() && raw.first().first != "user") {
            raw.removeAt(0)
        }
        val cleaned = mutableListOf<Pair<String, Content>>()
        for (item in raw) {
            if (cleaned.isNotEmpty() && cleaned.last().first == item.first) {
                // Replace prior consecutive same-role turn to keep strict user/model alternation
                cleaned[cleaned.lastIndex] = item
            } else {
                cleaned.add(item)
            }
        }
        while (cleaned.isNotEmpty() && cleaned.last().first != "model") {
            cleaned.removeAt(cleaned.lastIndex)
        }
        return cleaned.map { it.second }
    }

    private fun buildUserContent(context: Context, prompt: String, files: List<String>): Content {
        return buildRoleContent(context, null, prompt, files)
    }

    private fun buildRoleContent(
        context: Context,
        role: String?,
        prompt: String,
        files: List<String>
    ): Content {
        val textParts = mutableListOf<String>()
        if (prompt.isNotBlank()) textParts.add(prompt)

        val bitmaps = mutableListOf<Bitmap>()
        for (id in files) {
            val f = Attachments.file(context, id) ?: continue
            if (!f.isFile) continue
            if (Attachments.isImage(id)) {
                val bmp = decodeScaledBitmap(f)
                if (bmp != null) {
                    bitmaps.add(bmp)
                } else {
                    textParts.add("[Attached image: ${Attachments.name(id)}]")
                }
            } else {
                val inlineText = readSmallTextAttachment(f, Attachments.name(id))
                if (inlineText != null) textParts.add(inlineText)
                else textParts.add("[Attached file: ${Attachments.name(id)} (${f.length()} bytes)]")
            }
        }

        val combinedText = if (textParts.isEmpty() && bitmaps.isNotEmpty()) {
            "Analyze the attached image(s)."
        } else {
            textParts.joinToString("\n\n")
        }

        return if (role == null) {
            content {
                for (bmp in bitmaps) {
                    image(bmp)
                }
                if (combinedText.isNotEmpty()) {
                    text(combinedText)
                }
            }
        } else {
            content(role) {
                for (bmp in bitmaps) {
                    image(bmp)
                }
                if (combinedText.isNotEmpty()) {
                    text(combinedText)
                }
            }
        }
    }

    private fun decodeScaledBitmap(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_INLINE_IMAGE_SIDE) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.path, opts)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode attached image ${file.name}", e)
            null
        }
    }

    private fun readSmallTextAttachment(file: File, displayName: String): String? {
        if (file.length() > MAX_TEXT_FILE_BYTES) return null
        val lower = displayName.lowercase(Locale.ROOT)
        val textExt = lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".json") ||
            lower.endsWith(".csv") || lower.endsWith(".xml") || lower.endsWith(".yaml") ||
            lower.endsWith(".yml") || lower.endsWith(".py") || lower.endsWith(".js") ||
            lower.endsWith(".ts") || lower.endsWith(".kt") || lower.endsWith(".java") ||
            lower.endsWith(".sh") || lower.endsWith(".log") || lower.endsWith(".html")
        if (!textExt) return null
        return try {
            val body = file.readText(StandardCharsets.UTF_8)
            "[Attached file: $displayName]\n```\n$body\n```"
        } catch (_: Exception) {
            null
        }
    }
}
