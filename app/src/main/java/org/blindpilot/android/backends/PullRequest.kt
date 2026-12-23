package org.blindpilot.android.backends

import okhttp3.OkHttpClient
import okhttp3.Request
import org.blindpilot.android.core.Cancellation
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Reads a public GitHub pull request in words. No sign-in, so private repositories are not found. */
class PullRequest(private val api: String = "https://api.github.com",
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()) {
    fun report(link: String, cancellation: Cancellation): String {
        val (repo, number) = requireNotNull(LINK.find(link)) { "This is not a GitHub pull request link." }.destructured
        val pull = get("repos/$repo/pulls/$number", cancellation)
        val runs = get("repos/$repo/commits/${pull.getJSONObject("head").getString("sha")}/check-runs?per_page=100", cancellation).getJSONArray("check_runs")
        val checks = (0 until runs.length()).map(runs::getJSONObject).map { it.getString("name") to if (it.isNull("conclusion")) it.getString("status").replace('_', ' ') else it.getString("conclusion").replace('_', ' ') }
        val state = when { pull.optBoolean("merged") -> "merged"; pull.optBoolean("draft") -> "draft"; else -> pull.getString("state") }
        val merge = if (state == "merged" || state == "closed") "" else when (pull.optString("mergeable_state")) {
            "clean" -> "Ready to merge."; "dirty" -> "Has conflicts."; "blocked" -> "Merging is blocked by a required review or check."
            "behind" -> "Behind the target branch."; "unstable" -> "Can be merged, but a check has not passed."; else -> ""
        }
        return listOf("${pull.getString("title")}\n$repo number $number, $state, by ${pull.getJSONObject("user").getString("login")}", merge,
            "${pull.optInt("changed_files")} files changed, ${pull.optInt("additions")} lines added, ${pull.optInt("deletions")} removed.",
            if (checks.isEmpty()) "No checks." else "Checks:\n" + checks.sortedBy { it.second == "success" }.joinToString("\n") { "${it.first}: ${it.second}" }).filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private fun get(path: String, cancellation: Cancellation): JSONObject {
        cancellation.check()
        val call = client.newCall(Request.Builder().url("$api/$path").header("Accept", "application/vnd.github+json").build())
        cancellation.onCancel(call::cancel)
        call.execute().use { response ->
            if (response.code == 404) throw IOException("GitHub does not show this pull request. It may be private.")
            if (response.code == 403 || response.code == 429) throw IOException("GitHub's limit for requests without sign-in is reached. Try again in an hour.")
            if (!response.isSuccessful) throw IOException("GitHub answered HTTP ${response.code}.")
            return JSONObject(response.body!!.string())
        }
    }

    companion object { val LINK = Regex("https://github\\.com/([\\w.-]+/[\\w.-]+)/pull/(\\d+)") }
}
