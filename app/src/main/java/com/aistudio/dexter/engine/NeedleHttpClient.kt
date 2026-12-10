package com.aistudio.dexter.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class NeedleHttpClient(
    private val context: Context?,
    private val baseUrl: String = "http://127.0.0.1:8081"
) {

    companion object {
        private const val TAG = "NeedleHttpClient"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Parses BOTH legacy Dexter envelope JSON and real `needle3` ELF binary JSON:
         * `{"text":"...","function_calls":[{"name":"create_task","arguments":{"title":"..."}}],"confidence":0.9}`
         */
        fun parseNeedleOutputToEnvelope(jsonStr: String): Map<String, Any?>? {
            return try {
                val startIdx = jsonStr.indexOf('{')
                val cleaned = if (startIdx >= 0) jsonStr.substring(startIdx) else jsonStr
                val element = JSONObject(cleaned)
                val map = mutableMapOf<String, Any?>()

                if (element.has("request_id") && !element.isNull("request_id")) map["request_id"] = element.optString("request_id")
                if (element.has("confidence") && !element.isNull("confidence")) {
                    val c = element.optDouble("confidence", Double.NaN)
                    if (!c.isNaN()) map["confidence"] = c
                }
                if (element.has("needs_clarification") && !element.isNull("needs_clarification")) {
                    map["needs_clarification"] = element.optBoolean("needs_clarification")
                }
                if (element.has("clarification_prompt") && !element.isNull("clarification_prompt")) {
                    map["clarification_prompt"] = element.optString("clarification_prompt")
                }
                if (element.has("text") && !element.isNull("text")) map["text"] = element.optString("text")

                // Legacy nested "action" schema
                element.optJSONObject("action")?.let { actionObj ->
                    map["action"] = parseActionObject(actionObj)
                }

                // Real `needle3` ELF binary "function_calls" array schema
                if (map["action"] == null) {
                    val fnCalls = element.optJSONArray("function_calls")
                    val firstCall = if (fnCalls != null && fnCalls.length() > 0) fnCalls.optJSONObject(0) else null
                    if (firstCall != null) {
                        val nestedFn = firstCall.optJSONObject("function")
                        val fnName = firstCall.optString("name", "").ifBlank { nestedFn?.optString("name", "") ?: "" }
                        val rawArgs = firstCall.optJSONObject("arguments") ?: nestedFn?.optJSONObject("arguments")
                        if (fnName.isNotBlank()) {
                            val normalizedIntent = DexterContractValidator.normalizeIntent(fnName)
                            val paramsMap = mutableMapOf<String, Any?>()
                            if (rawArgs != null) {
                                val keys = rawArgs.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    paramsMap[k] = extractJsonPrimitiveValue(rawArgs.opt(k))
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

        private fun parseActionObject(actionObj: JSONObject): Map<String, Any?> {
            val actionMap = mutableMapOf<String, Any?>()
            if (actionObj.has("intent") && !actionObj.isNull("intent")) actionMap["intent"] = actionObj.optString("intent")
            if (actionObj.has("actor_type") && !actionObj.isNull("actor_type")) actionMap["actor_type"] = actionObj.optString("actor_type")
            if (actionObj.has("confirmed") && !actionObj.isNull("confirmed")) actionMap["confirmed"] = actionObj.optBoolean("confirmed")
            actionObj.optJSONObject("parameters")?.let { paramsObj ->
                val paramsMap = mutableMapOf<String, Any?>()
                val keys = paramsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    paramsMap[k] = extractJsonPrimitiveValue(paramsObj.opt(k))
                }
                actionMap["parameters"] = paramsMap
            }
            return actionMap
        }

        private fun extractJsonPrimitiveValue(v: Any?): Any {
            return when (v) {
                null, JSONObject.NULL -> "null"
                is String -> v
                is Int -> v.toLong()
                is Long -> v
                is Float -> v.toDouble()
                is Double -> v
                is Boolean -> v
                is JSONArray, is JSONObject -> v.toString()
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

            val payload = JSONObject().put("input", text).toString()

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
