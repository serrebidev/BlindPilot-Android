package org.blindpilot.android.remote

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BrynifyClientTest {
    private class ScriptedTransport(vararg answers: Pair<Int, String>) : BrynifyClient.Transport {
        val calls = mutableListOf<Call>()
        private val queue = answers.toMutableList()

        data class Call(val method: String, val url: String, val headers: Map<String, String>, val body: String?, val timeoutSec: Int)

        override fun call(method: String, url: String, headers: Map<String, String>, body: String?, timeoutSec: Int): Pair<Int, String> {
            calls += Call(method, url, headers, body, timeoutSec)
            return queue.removeAt(0)
        }
    }

    private fun client(transport: ScriptedTransport, token: String = "", deviceId: String = "") =
        BrynifyClient(token = token, deviceId = deviceId, serverOverride = "https://example.test", appKeyOverride = "key-1", transport = transport)

    private fun json(payload: String, status: Int = 200) = status to payload

    @Test fun callSendsAppKeyTokenAndDeviceHeaders() {
        val transport = ScriptedTransport(json("""{"ok":true}"""))
        val result = client(transport, token = "tok", deviceId = "dev-1").me()
        assertTrue(result.ok)
        val call = transport.calls.single()
        assertEquals("GET", call.method)
        assertEquals("https://example.test/api/v1/game/auth/me", call.url)
        assertEquals("key-1", call.headers["X-Game-Key"])
        assertEquals("tok", call.headers["X-Player-Token"])
        assertEquals("dev-1", call.headers["X-Device-Id"])
    }

    @Test fun loginStoresTheToken() {
        val transport = ScriptedTransport(json("""{"player_token":"abc"}"""))
        val bry = client(transport)
        val result = bry.login("someone", "secret")
        assertTrue(result.ok)
        assertEquals("abc", bry.token)
        assertEquals(JSONObject("""{"username":"someone","password":"secret"}""").toString(), JSONObject(transport.calls.single().body!!).toString())
    }

    @Test fun expiredSignInGetsTheReadableWords() {
        val transport = ScriptedTransport(json("""{"error":"player_session_invalid","message":"nope"}""", 401))
        val result = client(transport, token = "old").me()
        assertTrue(result.signedOut)
        assertEquals("Your Brynify sign-in has expired. Sign in again.", result.error)
    }

    @Test fun askPollsUntilReplied() {
        val transport = ScriptedTransport(
            json("""{"requests":[{"id":"r1","status":"pending"}]}"""),
            json("""{"id":"r1","status":"replied","ok":true,"reply":{"pong":1}}"""),
        )
        val result = client(transport, token = "tok").ask("dev-2", "blindpilot.list", JSONObject(), timeoutSec = 30)
        assertTrue(result.ok)
        assertEquals(1, result.data?.optInt("pong"))
        assertEquals("blindpilot.list", JSONObject(transport.calls[0].body!!).optString("action"))
        assertTrue(transport.calls[1].url.endsWith("/requests/r1?wait=25"))
    }

    @Test fun askRefusedCarriesTheDeviceError() {
        val transport = ScriptedTransport(
            json("""{"requests":[{"id":"r1","status":"replied","ok":false,"error":"Nothing is open here."}]}""")
        )
        val result = client(transport, token = "tok").ask("dev-2", "blindpilot.list", JSONObject())
        assertFalse(result.ok)
        assertEquals("refused", result.code)
        assertEquals("Nothing is open here.", result.error)
    }

    @Test fun askNotFoundSaysTheDeviceIsGone() {
        val transport = ScriptedTransport(json("""{"error":"not_found"}""", 404))
        val result = client(transport, token = "tok").ask("gone", "blindpilot.list", JSONObject())
        assertFalse(result.ok)
        assertTrue(result.error.contains("not one of your devices"))
    }

    @Test fun registerDeviceSendsAndroidPlatform() {
        val transport = ScriptedTransport(json("""{"device_id":"d1"}"""))
        val result = client(transport, token = "tok").registerDevice("Tablet", "0.9.0")
        assertTrue(result.ok)
        val body = JSONObject(transport.calls.single().body!!)
        assertEquals("android", body.optString("platform"))
        assertEquals("Tablet", body.optString("name"))
    }
}
