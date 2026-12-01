package org.blindpilot.android.backends

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.blindpilot.android.core.Account
import org.blindpilot.android.core.Cancellation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class UsageReportTest {
    @Test fun openRouterReportsUsageAndBalanceOthersSayTheyDoNot() {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setBody("""{"data":{"usage":25.75,"limit_remaining":null,"is_free_tier":false}}"""))
            server.enqueue(MockResponse().setBody("""{"data":{"total_credits":100,"total_usage":25.75}}"""))
            val report = UsageReport.fetch(Account(name = "OR", provider = "openrouter", apiKey = "k"), Cancellation(), server.url("/v1").toString().trimEnd('/'))
            assertTrue(report, report.contains("Usage: 25.75"))
            assertTrue(report, report.contains("Balance: 74.25"))
            assertTrue(report, report.contains("Free tier: no"))
            assertFalse("Unknown limit stays unknown", report.contains("Limit remaining"))
            assertEquals("Bearer k", server.takeRequest().getHeader("Authorization"))
        } finally { server.shutdown() }
        assertTrue(UsageReport.fetch(Account(name = "C", provider = "claude"), Cancellation()).contains("does not publish"))
    }
}
