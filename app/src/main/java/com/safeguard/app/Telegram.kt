package com.safeguard.app

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/** Very small Telegram Bot API client (no extra libraries). Call from a background thread only. */
object Telegram {

    class Result(val ok: Boolean, val error: String = "", val permanent: Boolean = false)

    fun sendMessage(token: String, chatId: String, text: String): Result {
        val body = JSONObject()
            .put("chat_id", chatId)
            .put("text", text)
        return post(token, chatId, "sendMessage", body)
    }

    fun sendLocation(token: String, chatId: String, lat: Double, lon: Double, accuracyM: Float): Result {
        val body = JSONObject()
            .put("chat_id", chatId)
            .put("latitude", lat)
            .put("longitude", lon)
        if (accuracyM >= 1f && accuracyM <= 1500f) {
            body.put("horizontal_accuracy", accuracyM.toDouble())
        }
        return post(token, chatId, "sendLocation", body)
    }

    private fun post(token: String, chatId: String, method: String, body: JSONObject): Result {
        if (token.isBlank() || chatId.isBlank()) {
            return Result(false, "Bot token or chat ID is empty (open Settings)", true)
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.telegram.org/bot$token/$method")
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code in 200..299) Result(true) else describe(code, text)
        } catch (e: UnknownHostException) {
            Result(false, "No internet (cannot reach Telegram)")
        } catch (e: SocketTimeoutException) {
            Result(false, "Internet too slow (timeout)")
        } catch (e: IOException) {
            Result(false, "Network error: " + (e.message ?: "unknown"))
        } catch (e: Exception) {
            Result(false, "Unexpected error: " + (e.message ?: "unknown"))
        } finally {
            conn?.disconnect()
        }
    }

    private fun describe(code: Int, responseText: String): Result {
        var desc = ""
        try {
            desc = JSONObject(responseText).optString("description", "")
        } catch (e: Exception) {
            // not JSON, ignore
        }
        return when {
            code == 401 || code == 404 ->
                Result(false, "Bad bot token (Telegram says: ${desc.ifEmpty { "Unauthorized" }})", true)
            code == 400 && desc.contains("chat not found", ignoreCase = true) ->
                Result(false, "Bad chat ID, or you have not pressed Start in the bot chat yet", true)
            code == 403 ->
                Result(false, "Bot is not allowed to message this chat (press Start in the bot chat)", true)
            code == 429 ->
                Result(false, "Telegram rate limit, will retry")
            else ->
                Result(false, "Telegram error $code: ${desc.ifEmpty { "unknown" }}", code == 400)
        }
    }
}
