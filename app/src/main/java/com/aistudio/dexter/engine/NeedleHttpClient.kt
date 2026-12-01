package com.aistudio.dexter.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class NeedleHttpClient(
    private val context: Context?,
    private val baseUrl: String = "http://127.0.0.1:8081"
) {

    companion object {
        private const val TAG = "NeedleHttpClient"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val jsonParser = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /**
         * Parses BOTH legacy Dexter envelope JSON and real `needle3` ELF binary JSON:
         * `{"text":"...","function_calls":[{"name":"create_task","arguments":{"title":"..."}}],"confidence":0.9}`
         */
        fun parseNeedleOutputToEnvelope(jsonStr: String): Map<String, Any?>? {
            return try {
                val startIdx = jsonStr.indexOf('{')
                val cleaned = if (startIdx >= 0) jsonStr.substring(startIdx) else jsonStr
                val element = jsonParser.parseToJsonElement(cleaned).jsonObject
                val map = mutableMapOf<String, Any?>()

                element["request_id"]?.jsonPrimitive?.contentOrNull?.let { map["request_id"] = it }
                element["confidence"]?.jsonPrimitive?.doubleOrNull?.let { map["confidence"] = it }
                element["needs_clarification"]?.jsonPrimitive?.booleanOrNull?.let { map["needs_clarification"] = it }
                element["clarification_prompt"]?.jsonPrimitive?.contentOrNull?.let { map["clarification_prompt"] = it }
                element["text"]?.jsonPrimitive?.contentOrNull?.let { map["text"] = it }

                // Legacy nested "action" schema
                element["action"]?.jsonObject?.let { actionObj ->
                    map["action"] = parseActionObject(actionObj)
                }

                // Real `needle3` ELF binary "function_calls" array schema
                if (map["action"] == null) {
                    val fnCalls = element["function_calls"]?.jsonArray
                    val firstCall = fnCalls?.firstOrNull()?.jsonObject
                    if (firstCall != null) {
                        val fnName = firstCall["name"]?.jsonPrimitive?.contentOrNull
                            ?: firstCall["function"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                        val rawArgs = firstCall["arguments"]?.jsonObject
                            ?: firstCall["function"]?.jsonObject?.get("arguments")?.jsonObject
                        if (!fnName.isNullOrBlank()) {
                            val normalizedIntent = DexterContractValidator.normalizeIntent(fnName)
                            val paramsMap = mutableMapOf<String, Any?>()
                            rawArgs?.let { argsObj ->
                                for ((k, v) in argsObj) {
                                    paramsMap[k] = extractJsonPrimitiveValue(v)
                                }
                            }
                            map["action"] = mapOf(
                                "intent" to normalizedIntent,
                                "actor_type" to "DEXTER",
                                "confirmed" to !DexterContractValidator.isDestructive(normalizedIntent),
                                "parameters" to paramsMap
                            )
                            if (map["confidence"] == null || (map["confidence"] as? Double ?: 0.0) == 0.0) {
                                map["confidence"] = 0.85
                            }
                        }
                    }
                }

                map
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing Needle output JSON: ${e.message}")
                null
            }
        }

        private fun parseActionObject(actionObj: JsonObject): Map<String, Any?> {
            val actionMap = mutableMapOf<String, Any?>()
            actionObj["intent"]?.jsonPrimitive?.contentOrNull?.let { actionMap["intent"] = it }
            actionObj["actor_type"]?.jsonPrimitive?.contentOrNull?.let { actionMap["actor_type"] = it }
            actionObj["confirmed"]?.jsonPrimitive?.booleanOrNull?.let { actionMap["confirmed"] = it }
            actionObj["parameters"]?.jsonObject?.let { paramsObj ->
                val paramsMap = mutableMapOf<String, Any?>()
                for ((k, v) in paramsObj) {
                    paramsMap[k] = extractJsonPrimitiveValue(v)
                }
                actionMap["parameters"] = paramsMap
            }
            return actionMap
        }

        private fun extractJsonPrimitiveValue(v: JsonElement): Any {
            return when {
                v is JsonPrimitive && v.isString -> v.content
                v is JsonPrimitive && v.longOrNull != null -> v.long
                v is JsonPrimitive && v.doubleOrNull != null -> v.double
                v is JsonPrimitive && v.booleanOrNull != null -> v.boolean
                else -> v.toString()
            }
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    /**
     * Queries the running Needle 3 localhost HTTP server (`POST /complete`).
     */
    suspend fun queryLiveDaemon(userText: String, requestId: String = "req_needle"): ValidatedEnvelope? = withContext(Dispatchers.IO) {
        val rawMap = queryNeedle(userText) ?: return@withContext null
        if (rawMap["request_id"] == null) {
            val mutable = rawMap.toMutableMap()
            mutable["request_id"] = requestId
            return@withContext try {
                DexterContractValidator.validateEnvelope(mutable)
            } catch (e: Exception) {
                Log.w(TAG, "Needle daemon contract validation notice: ${e.message}")
                null
            }
        }
        return@withContext try {
            DexterContractValidator.validateEnvelope(rawMap)
        } catch (e: Exception) {
            Log.w(TAG, "Needle daemon contract validation notice: ${e.message}")
            null
        }
    }

    /**
     * Interprets natural language request through Needle 3 HTTP proposal with Tier 1 fallback.
     */
    suspend fun interpret(userText: String, requestId: String = "req_voice"): ValidatedEnvelope = withContext(Dispatchers.IO) {
        val trimmed = DexterIntentRouter.stripWakeWord(userText)

        // Tier 1 Fast-Path Check
        val fastPath = DexterIntentRouter.parse(trimmed)
        if (!fastPath.isNegationOrClarification && fastPath.intent != "UNKNOWN") {
            val actionContract = ActionContract(
                intent = fastPath.intent,
                parameters = fastPath.parameters,
                actorType = "USER",
                confirmed = !fastPath.requiresConfirmation,
                requestId = requestId
            )
            return@withContext ValidatedEnvelope(
                requestId = requestId,
                confidence = 0.99,
                needsClarification = false,
                action = actionContract
            )
        }

        // Tier 2: Query Localhost Needle 3 Daemon
        try {
            val proposal = queryNeedle(trimmed)
            if (proposal != null) {
                return@withContext DexterContractValidator.validateEnvelope(proposal)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Tier 2 Needle 3 query failed, falling back: ${e.message}")
        }

        if (fastPath.isNegationOrClarification && fastPath.intent == "NEGATION_SAFETY") {
            ValidatedEnvelope(
                requestId = requestId,
                confidence = 0.99,
                needsClarification = false,
                action = ActionContract("NEGATION_SAFETY", emptyMap(), "USER", true, requestId)
            )
        } else {
            ValidatedEnvelope(
                requestId = requestId,
                confidence = 0.0,
                needsClarification = true,
                action = null,
                clarificationPrompt = "I couldn't quite understand that request. Could you please rephrase?"
            )
        }
    }

    fun queryNeedleRaw(text: String): String? {
        return try {
            val resetRequest = Request.Builder()
                .url("$baseUrl/reset")
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(resetRequest).execute().close()

            val payload = buildJsonObject {
                put("input", text)
            }.toString()

            val completeRequest = Request.Builder()
                .url("$baseUrl/complete")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            httpClient.newCall(completeRequest).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryNeedle(text: String): Map<String, Any?>? {
        val bodyStr = queryNeedleRaw(text) ?: return null
        return parseNeedleOutputToEnvelope(bodyStr)
    }
}
