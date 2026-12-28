package com.perch.cam.away

import com.perch.cam.util.MiniJson
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountTicketsTest {
    private val service = "https://perch.example"
    private val config = checkNotNull(AccountConfig.create(service, "login.example", "api", "native"))
    private val room = "a".repeat(64)
    private val key = "b".repeat(64)
    private val ticket = "c".repeat(64) + ".00000000-0000-4000-8000-000000000001"
    private val calls = mutableListOf<Request>()

    /** Intercept every request before DNS. No real account, network, or Android context. */
    private fun fake(code: Int = 201, body: String = """{"ticket":"$ticket"}"""): AccountTickets {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls.add(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Test")
                .header("Location", "https://other.example/")
                .body(body.toResponseBody()).build()
        }.build()
        return AccountTickets(config, client)
    }

    @Test fun privateBuildNeedsNoAuth0OrTicket() {
        assertNull(AccountConfig.create(null, "login.example", "api", "native"))
        assertNull(AccountConfig.create(service, "", "", ""))
        assertNull(AccountConfig.create(service, "login.example", "", "native"))
        assertNull(AccountConfig.create("http://10.0.2.2:8787", "login.example", "api", "native"))
        assertNull(AccountConfig.create("$service/private", "login.example", "api", "native"))
        val request = roomRequest(service, room, "viewer", key, null, null)
        assertEquals("perch1, key.$key", request.header("Sec-WebSocket-Protocol"))
        assertNull(request.header("Authorization"))
    }

    @Test fun onlyExactConfiguredServiceGetsTickets() {
        val api = fake()
        for (address in listOf("http://perch.example", "$service:443", "$service.evil.example",
            "$service@other.example", "$service/path", "https://another.example")) {
            assertFalse(config.matches(address))
            assertThrows(IllegalArgumentException::class.java) { api.issue(address, room, "viewer", "test") }
        }
        assertThrows(IllegalArgumentException::class.java) { api.issue(service, room, "admin", "test") }
        assertThrows(IllegalArgumentException::class.java) { api.issue(service, "bad", "viewer", "test") }
        assertTrue(calls.isEmpty())
    }

    @Test fun publicHandshakeCannotDowngradeOrForwardItsTicket() {
        assertThrows(IllegalArgumentException::class.java) {
            roomRequest(service, room, "camera", key, null, config)
        }
        assertThrows(IllegalArgumentException::class.java) {
            roomRequest("https://other.example", room, "camera", key, ticket, config)
        }
    }

    @Test fun eachHandshakeGetsANewTicketAndOnlyThePostCarriesTheBearer() {
        val api = fake()
        for (role in listOf("camera", "viewer", "viewer")) {
            val issued = api.issue(service, room, role, "test")
            val request = calls.last()
            assertEquals("$service/v1/tickets", request.url.toString())
            assertEquals("POST", request.method)
            assertEquals("Bearer test", request.header("Authorization"))
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            assertEquals(mapOf("role" to role, "room" to room), MiniJson.parseObject(buffer.readUtf8()))
            val socket = roomRequest(service, room, role, key, issued, config)
            assertEquals("$service/v1/rooms/$room/$role", socket.url.toString())
            assertNull(socket.header("Authorization"))
            assertEquals("perch1, key.$key, ticket.$ticket", socket.header("Sec-WebSocket-Protocol"))
        }
        assertEquals(3, calls.size)
    }

    @Test fun errorsAndMalformedTicketsCannotProduceAHandshake() {
        for (code in listOf(302, 401, 403, 429, 503)) {
            val failure = assertThrows(TicketFailure::class.java) { fake(code).issue(service, room, "camera", "test") }
            assertEquals(code, failure.status)
        }
        for (body in listOf("{}", "x".repeat(2050), """{"ticket":"$ticket, extra"}""")) {
            assertThrows(TicketFailure::class.java) { fake(201, body).issue(service, room, "camera", "test") }
        }
        assertEquals(8, calls.size)
    }
}
