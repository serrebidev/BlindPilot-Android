package org.blindpilot.android.remote

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * The Brynify account system client: sign-in, devices, and requests between
 * computers. This mirrors the desktop client's wire protocol exactly (same
 * server, headers, and error words), so a phone signed into the same
 * account can drive the desktop BlindPilot here and be driven by it.
 * Blocking calls only: run them off the UI thread.
 *
 * The app key names the app to the server; what an account can reach still
 * needs its own sign-in. [server] is injectable for a local stand-in.
 */
class BrynifyClient(
    token: String = "",
    deviceId: String = "",
    private val serverOverride: String? = null,
    private val appKeyOverride: String? = null,
    private val transport: Transport = OkHttpTransport(),
) {
    var token: String = token
        private set
    var deviceId: String = deviceId
        private set

    val server: String get() = (serverOverride ?: SERVER).trimEnd('/')

    private val appKey: String get() = appKeyOverride ?: APP_KEY

    fun interface Transport {
        /** Returns HTTP status to body; throws [IOException] when nothing answered. */
        fun call(method: String, url: String, headers: Map<String, String>, body: String?, timeoutSec: Int): Pair<Int, String>
    }

    class OkHttpTransport : Transport {
        override fun call(method: String, url: String, headers: Map<String, String>, body: String?, timeoutSec: Int): Pair<Int, String> {
            val client = OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .followSslRedirects(false)
                .build()
            val request = Request.Builder().url(url)
            for ((key, value) in headers) request.header(key, value)
            val payload = body?.toRequestBody("application/json".toMediaType())
            when (method) {
                "GET" -> request.get()
                "DELETE" -> request.delete(payload)
                "POST" -> request.post(payload ?: "".toRequestBody(null))
                "PATCH" -> request.patch(payload ?: "".toRequestBody(null))
                else -> request.method(method, payload)
            }
            client.newCall(request.build()).execute().use { response ->
                return response.code to (response.body?.string() ?: "")
            }
        }
    }

    data class Result(
        val ok: Boolean = false,
        val status: Int = 0,
        val error: String = "",
        val code: String = "",
        val data: JSONObject? = null,
    ) {
        val signedOut: Boolean get() = status == 401
    }

    /** One request to the account server; [waitSec] is long-poll seconds. */
    fun call(method: String, path: String, body: JSONObject? = null, waitSec: Int = 0, cancelled: () -> Boolean = { false }): Result {
        if (cancelled()) return Result(error = "Cancelled")
        val url = server + "/api/v1/game" + path
        val headers = mutableMapOf("X-Game-Key" to appKey, "Accept" to "application/json")
        if (token.isNotEmpty()) headers["X-Player-Token"] = token
        if (deviceId.isNotEmpty()) headers["X-Device-Id"] = deviceId
        val timeout = maxOf(0, waitSec) + 25
        val (status, raw) = try {
            transport.call(method, url, headers, body?.toString(), timeout)
        } catch (error: IOException) {
            return Result(error = "Could not reach $server: ${error.message ?: "network error"}")
        }
        val parsed: JSONObject? = try {
            if (raw.isNotEmpty()) JSONObject(raw) else null
        } catch (_: Exception) {
            null
        }
        if (status in 200..299) return Result(ok = true, status = status, data = parsed ?: JSONObject())
        val code = parsed?.optString("error").orEmpty()
        var message = parsed?.optString("message").orEmpty()
        if (message.isEmpty()) message = "The account server answered $status"
        if (status == 401 && code == "player_session_invalid") {
            message = "Your Brynify sign-in has expired. Sign in again."
        }
        if (status == 429) {
            message = "The account server is getting too many requests from here. Wait a minute, then try again."
        }
        return Result(status = status, error = message, code = code)
    }

    fun login(user: String, password: String): Result {
        val result = call("POST", "/auth/login", JSONObject().put("username", user).put("password", password))
        if (result.ok) {
            val fresh = result.data?.optString("player_token").orEmpty()
            if (fresh.isNotEmpty()) {
                token = fresh
                return result
            }
            return result.copy(ok = false, error = "The account server did not sign you in.")
        }
        return if (result.status == 401 || result.status == 403) {
            result.copy(error = result.error.ifEmpty { "That username or password is not right." })
        } else result
    }

    fun me(): Result = call("GET", "/auth/me")

    fun logout(): Result {
        val result = call("POST", "/auth/logout", JSONObject())
        if (result.ok) {
            token = ""
            deviceId = ""
        }
        return result
    }

    fun devices(): Result = call("GET", "/devices")

    fun registerDevice(name: String, appVersion: String): Result = call(
        "POST", "/devices",
        JSONObject().put("name", name).put("platform", "android").put("app_version", appVersion),
    )

    /**
     * Sends [action] to one device and waits for its answer. [owner] names
     * the account a shared device belongs to; empty asks one of this
     * account's own devices. A device answering with an error comes back
     * ok=false with code "refused", like the desktop client.
     */
    fun ask(toDevice: String, action: String, data: JSONObject, timeoutSec: Int = 30, owner: String = "", cancelled: () -> Boolean = { false }): Result {
        val timeout = maxOf(1, timeoutSec)
        val deadline = System.nanoTime() + timeout.toLong() * 1_000_000_000L
        val hold = maxOf(1, minOf(timeout, 25))
        val body = JSONObject()
            .put("to", toDevice)
            .put("action", action)
            .put("data", data)
            .put("want_reply", true)
            .put("ttl", maxOf(30, timeout + 10))
            .put("wait", hold)
        if (owner.isNotEmpty()) body.put("owner", owner)
        var result = call("POST", "/requests", body, waitSec = hold, cancelled = cancelled)
        if (!result.ok) {
            if (result.code == "not_found") {
                result = result.copy(error = "That computer is not one of your devices any more.")
            }
            return result
        }
        var request: JSONObject? = result.data?.optJSONArray("requests")?.optJSONObject(0)
        while (!request?.optString("status").isTerminal()) {
            if (cancelled() || request == null) break
            val wait = minOf(((deadline - System.nanoTime()) / 1_000_000_000L).toInt(), 25)
            val id = request.optString("id")
            if (wait <= 0 || id.isEmpty()) break
            val again = call("GET", "/requests/" + URLEncoder.encode(id, "UTF-8") + "?wait=" + wait, waitSec = wait, cancelled = cancelled)
            if (!again.ok) return again
            request = again.data
        }
        val status = request?.optString("status").orEmpty()
        if (status != "replied") {
            return Result(status = 200, code = "no_answer", error = "It did not answer. Is BlindPilot running there, and signed in?")
        }
        if (request?.optBoolean("ok", true) == false) {
            return Result(status = 200, code = "refused", error = request.optString("error").ifEmpty { "It could not do that." })
        }
        return Result(ok = true, status = 200, data = request?.optJSONObject("reply"))
    }

    private fun String?.isTerminal(): Boolean = this == "replied" || this == "expired"

    companion object {
        const val ACTION_LIST = "blindpilot.list"
        const val ACTION_WATCH = "blindpilot.watch"
        const val ACTION_SEND = "blindpilot.send"
        const val ACTION_STOP = "blindpilot.stop"
        const val ACTION_ANSWER = "blindpilot.answer"
        const val ACTION_MESSAGE = "blindpilot.message"
        const val ACTION_NEW = "blindpilot.new"
        const val ACTION_MODELS = "blindpilot.models"
        const val ACTION_SET = "blindpilot.set"
        const val ACTION_EDIT = "blindpilot.edit"
        const val ACTION_DELETE = "blindpilot.delete"
        const val ACTION_ACCOUNT = "blindpilot.account"
        const val WATCH_HOLD_SEC = 20
        const val ASK_TIMEOUT_SEC = 30

        const val SERVER = "https://account.brynify.me"
        // The published project key presented by default; see the class note.
        const val APP_KEY = "bfy_g_Q3wFOPQG3dRcrE8usCUIvvYqeoB_HKB8"
    }
}
