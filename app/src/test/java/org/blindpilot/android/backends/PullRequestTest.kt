package org.blindpilot.android.backends

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.blindpilot.android.core.Cancellation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PullRequestTest {
    @Test fun reportsStateAndFailedChecksFirst() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("""{"title":"Fix it","state":"open","mergeable_state":"dirty","changed_files":2,"additions":5,"deletions":1,"user":{"login":"sam"},"head":{"sha":"abc"}}"""))
        server.enqueue(MockResponse().setBody("""{"check_runs":[{"name":"lint","status":"completed","conclusion":"success"},{"name":"test","status":"in_progress","conclusion":null}]}"""))
        val report = PullRequest(server.url("").toString().trimEnd('/')).report("See https://github.com/o/r/pull/7/files", Cancellation())
        assertTrue(report, report.startsWith("Fix it\no/r number 7, open, by sam\n\nHas conflicts."))
        assertTrue(report, report.endsWith("Checks:\ntest: in progress\nlint: success"))
        assertEquals("/repos/o/r/pulls/7", server.takeRequest().path)
    }
}
