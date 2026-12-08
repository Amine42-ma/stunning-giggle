package com.amine.app.ai

import com.amine.app.data.model.ApiFormat
import com.amine.app.data.model.ApiSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * عميل HTTP يدعم صيغتين عبر البث (SSE):
 *  - Anthropic:  POST /v1/messages  (x-api-key)
 *  - OpenAI-compatible: POST /chat/completions  (Authorization: Bearer)
 */
class HttpAiClient : AiClient {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.MINUTES)
        .retryOnConnectionFailure(true)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override suspend fun complete(
        settings: ApiSettings,
        request: AiRequest,
        onDelta: (String) -> Unit
    ): AiResponse = withContext(Dispatchers.IO) {
        val call = http.newCall(buildRequest(settings, request))
        coroutineScope {
            // عند إلغاء العملية (زر إيقاف) نلغي الاتصال ليتوقف القراءة الحاجزة فوراً.
            val watcher = launch {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                executeAndRead(call, settings, onDelta)
            } catch (e: IOException) {
                ensureActive()
                throw ApiException(ErrorKind.NETWORK, networkMessage(e))
            } finally {
                watcher.cancel()
            }
        }
    }

    // ───────────────────────── بناء الطلب ─────────────────────────

    private fun buildRequest(settings: ApiSettings, request: AiRequest): Request {
        val model = settings.model.trim()
        val bodyJson: JsonObject = when (settings.format) {
            ApiFormat.ANTHROPIC -> buildJsonObject {
                put("model", model)
                put("max_tokens", request.maxTokens)
                put("stream", true)
                put("system", request.system)
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "user")
                        put("content", request.user)
                    }
                }
            }
            ApiFormat.OPENAI -> buildJsonObject {
                put("model", model)
                put("max_tokens", request.maxTokens)
                put("stream", true)
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "system")
                        put("content", request.system)
                    }
                    addJsonObject {
                        put("role", "user")
                        put("content", request.user)
                    }
                }
            }
        }
        val body = bodyJson.toString().toRequestBody(JSON_MEDIA)
        try {
            val builder = Request.Builder()
                .url(settings.endpoint.trim())
                .post(body)
                .header("Accept", "text/event-stream")
            when (settings.format) {
                ApiFormat.ANTHROPIC -> builder
                    .header("x-api-key", settings.apiKey.trim())
                    .header("anthropic-version", "2023-06-01")
                ApiFormat.OPENAI -> builder
                    .header("Authorization", "Bearer ${settings.apiKey.trim()}")
            }
            return builder.build()
        } catch (e: IllegalArgumentException) {
            throw ApiException(
                ErrorKind.BAD_REQUEST,
                "رابط الـ Endpoint أو المفتاح غير صالح. تحقق منهما في الإعدادات."
            )
        }
    }

    // ───────────────────────── التنفيذ والقراءة ─────────────────────────

    private fun executeAndRead(call: Call, settings: ApiSettings, onDelta: (String) -> Unit): AiResponse =
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw mapHttpError(response.code, response.body?.string().orEmpty())
            }
            val source = response.body?.source()
                ?: throw ApiException(ErrorKind.BAD_RESPONSE, "رد فارغ من الخادم.")
            when (settings.format) {
                ApiFormat.ANTHROPIC -> readAnthropic(source, onDelta)
                ApiFormat.OPENAI -> readOpenAi(source, onDelta)
            }
        }

    private fun readAnthropic(source: BufferedSource, onDelta: (String) -> Unit): AiResponse {
        val text = StringBuilder()
        val stray = StringBuilder()
        var stopReason: String? = null
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) {
                collectStray(line, stray)
                continue
            }
            val data = line.substring(5).trim()
            if (data.isEmpty()) continue
            val obj = parseObject(data) ?: continue
            when (obj.str("type")) {
                "content_block_delta" -> {
                    val delta = obj["delta"] as? JsonObject
                    if (delta?.str("type") == "text_delta") {
                        val piece = delta?.str("text").orEmpty()
                        if (piece.isNotEmpty()) {
                            text.append(piece)
                            onDelta(piece)
                        }
                    }
                }
                "message_delta" -> {
                    val reason = (obj["delta"] as? JsonObject)?.str("stop_reason")
                    if (reason != null) stopReason = reason
                }
                "error" -> {
                    val err = obj["error"] as? JsonObject
                    throw streamError(err?.str("type"), err?.str("message"))
                }
            }
        }
        return finish(text, stray, truncated = stopReason == "max_tokens")
    }

    private fun readOpenAi(source: BufferedSource, onDelta: (String) -> Unit): AiResponse {
        val text = StringBuilder()
        val stray = StringBuilder()
        var finishReason: String? = null
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) {
                collectStray(line, stray)
                continue
            }
            val data = line.substring(5).trim()
            if (data.isEmpty()) continue
            if (data == "[DONE]") break
            val obj = parseObject(data) ?: continue
            val err = obj["error"]
            if (err != null && err !is kotlinx.serialization.json.JsonNull) {
                val errObj = err as? JsonObject
                throw streamError(errObj?.str("type") ?: errObj?.str("code"), errObj?.str("message"))
            }
            val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
            val piece = (choice["delta"] as? JsonObject)?.str("content").orEmpty()
            if (piece.isNotEmpty()) {
                text.append(piece)
                onDelta(piece)
            }
            val reason = choice.str("finish_reason")
            if (reason != null) finishReason = reason
        }
        return finish(text, stray, truncated = finishReason == "length")
    }

    private fun finish(text: StringBuilder, stray: StringBuilder, truncated: Boolean): AiResponse {
        if (text.isEmpty()) {
            val detail = if (stray.isNotEmpty()) " التفاصيل: $stray" else ""
            throw ApiException(
                ErrorKind.BAD_RESPONSE,
                "لم يرجع النموذج أي نص (أو أن الخادم لا يدعم البث).$detail"
            )
        }
        return AiResponse(text.toString(), truncated)
    }

    private fun collectStray(line: String, stray: StringBuilder) {
        if (line.isBlank() || line.startsWith("event:") || line.startsWith(":")) return
        if (stray.length < 400) stray.append(line.take(400))
    }

    // ───────────────────────── الأخطاء ─────────────────────────

    private fun mapHttpError(code: Int, body: String): ApiException {
        val detail = extractErrorMessage(body)
        val lower = "$detail $body".lowercase()
        val looksLikeQuota = QUOTA_WORDS.any { it in lower }
        val kind = when {
            code == 401 || code == 403 -> ErrorKind.AUTH
            code == 402 -> ErrorKind.QUOTA
            looksLikeQuota && (code == 400 || code == 429) -> ErrorKind.QUOTA
            code == 429 -> ErrorKind.RATE_LIMIT
            code == 404 -> ErrorKind.BAD_REQUEST
            code in 500..599 -> ErrorKind.SERVER
            code == 400 || code == 413 || code == 422 -> ErrorKind.BAD_REQUEST
            else -> ErrorKind.UNKNOWN
        }
        val summary = when (kind) {
            ErrorKind.AUTH -> "مفتاح الـ API غير صالح أو لا يملك صلاحية (HTTP $code)."
            ErrorKind.QUOTA -> "انتهى الرصيد أو الحصة المتاحة لهذا المفتاح (HTTP $code)."
            ErrorKind.RATE_LIMIT -> "تم تجاوز الحد المسموح من الطلبات مؤقتاً (HTTP $code). انتظر قليلاً ثم تابع."
            ErrorKind.SERVER -> "الخادم مشغول أو متعطل مؤقتاً (HTTP $code). حاول المتابعة بعد قليل."
            ErrorKind.BAD_REQUEST -> "الطلب مرفوض (HTTP $code). تحقق من الـ Endpoint واسم النموذج والحد الأقصى للتوكنز."
            else -> "خطأ من الخادم (HTTP $code)."
        }
        return ApiException(kind, "$summary\n$detail".trim(), code)
    }

    private fun streamError(type: String?, message: String?): ApiException {
        val t = (type ?: "").lowercase()
        val m = (message ?: "").lowercase()
        val kind = when {
            "authentication" in t || "permission" in t || "invalid_api_key" in t -> ErrorKind.AUTH
            "billing" in t || "quota" in t || QUOTA_WORDS.any { it in m } -> ErrorKind.QUOTA
            "rate_limit" in t -> ErrorKind.RATE_LIMIT
            "overloaded" in t || "api_error" in t || "server" in t -> ErrorKind.SERVER
            else -> ErrorKind.UNKNOWN
        }
        return ApiException(kind, "خطأ أثناء استقبال الرد: ${message ?: type ?: "غير معروف"}")
    }

    private fun networkMessage(e: IOException): String = when (e) {
        is SocketTimeoutException -> "انتهت مهلة الاتصال بالخادم. حاول المتابعة."
        is UnknownHostException -> "تعذر الوصول إلى الخادم. تحقق من الإنترنت ومن رابط الـ Endpoint."
        else -> "خطأ في الاتصال: ${e.message ?: e.javaClass.simpleName}"
    }

    private fun extractErrorMessage(body: String): String {
        val obj = parseObject(body) ?: return body.take(300)
        return when (val err = obj["error"]) {
            is JsonObject -> err.str("message") ?: body.take(300)
            is JsonPrimitive -> err.contentOrNull ?: body.take(300)
            else -> obj.str("message") ?: body.take(300)
        }
    }

    // ───────────────────────── أدوات JSON ─────────────────────────

    private fun parseObject(data: String): JsonObject? =
        try {
            json.parseToJsonElement(data) as? JsonObject
        } catch (e: Exception) {
            null
        }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        val QUOTA_WORDS = listOf(
            "credit balance", "insufficient", "quota", "billing", "payment", "exceeded your current"
        )
    }
}
