package org.blindpilot.android.backends

import okhttp3.OkHttpClient
import okhttp3.Request
import org.blindpilot.android.core.Account
import org.blindpilot.android.core.Cancellation
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * One account's usage, limit and balance, as far as its provider reports them.
 * Unknown values stay unknown: nothing here estimates a bill.
 */
object UsageReport {
    private val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).followRedirects(false).build()

    fun fetch(account: Account, cancellation: Cancellation, base: String = "https://openrouter.ai/api/v1"): String {
        val head = "Account: ${account.name}\nProvider: ${ProviderCatalog.find(account.provider)?.label ?: account.provider}"
        if (account.provider != "openrouter") return "$head\n${when (account.provider) {
            "local" -> "On-device models run on this device, so there is no usage or balance to report."
            else -> "This provider does not publish usage for this account."
        }}"
        val key = get("$base/key", account.apiKey, cancellation).optJSONObject("data") ?: JSONObject()
        val lines = mutableListOf(head)
        fun number(label: String, value: Any?) { (value as? Number)?.let { lines += "$label: ${java.math.BigDecimal(it.toString()).stripTrailingZeros().toPlainString()}" } }
        number("Usage", key.opt("usage"))
        number("Limit remaining", key.opt("limit_remaining"))
        if (key.has("is_free_tier")) lines += "Free tier: ${if (key.optBoolean("is_free_tier")) "yes" else "no"}"
        try {
            val credits = get("$base/credits", account.apiKey, cancellation).optJSONObject("data")
            if (credits != null) {
                val total = credits.optDouble("total_credits", Double.NaN); val used = credits.optDouble("total_usage", Double.NaN)
                if (!total.isNaN() && !used.isNaN()) number("Balance", total - used)
            }
        } catch (e: IOException) { if (cancellation.cancelled) throw e; lines += "Balance unavailable; usage above still applies." }
        if (lines.size == 1) lines += "OpenRouter reported no usage or balance."
        return lines.joinToString("\n")
    }

    private fun get(url: String, key: String, cancellation: Cancellation): JSONObject {
        cancellation.check()
        val request = Request.Builder().url(url).apply { if (key.isNotBlank()) header("Authorization", "Bearer $key") }.build()
        val call = client.newCall(request)
        cancellation.onCancel(call::cancel)
        return call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("OpenRouter answered HTTP ${response.code}.")
            JSONObject(response.body?.string() ?: "{}")
        }
    }
}
