package no.nav.emottak.ebms.async

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import no.nav.emottak.ebms.async.leadership.TestLeadership
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class LeaderStatusRouteTest {
    @Test
    fun `reports observed leader from any pod and clears unknown leadership`() = testApplication {
        val leadership = TestLeadership("pod-1", "pod-2")
        application {
            installContentNegotiation()
            routing { leaderStatus(leadership) }
        }

        suspend fun assertStatus(status: HttpStatusCode, expected: LeaderStatus) {
            val response = client.get("/internal/leader")
            assertEquals(status, response.status)
            assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            assertEquals(expected, Json.decodeFromString<LeaderStatus>(response.bodyAsText()))
        }

        assertStatus(HttpStatusCode.OK, LeaderStatus("pod-1", "pod-2", false))
        leadership.leader.value = "pod-1"
        assertStatus(HttpStatusCode.OK, LeaderStatus("pod-1", "pod-1", true))
        leadership.leader.value = null
        assertStatus(HttpStatusCode.ServiceUnavailable, LeaderStatus("pod-1", null, false))
    }
}
