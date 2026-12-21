package no.nav.emottak.ebms.async

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import no.nav.emottak.ebms.async.persistence.repository.PayloadRepository
import no.nav.emottak.ebms.async.persistence.repository.SkipRetryRepository
import no.nav.emottak.ebms.async.util.EventRegistrationService
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.token.support.v3.IssuerConfig
import no.nav.security.token.support.v3.TokenSupportConfig
import no.nav.security.token.support.v3.tokenValidationSupport
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

// TODO: Fjern @Disabled når roller i yaml-filene har blitt rullet ut i dev og prod:
@Disabled
class RoleAuthorizationTest {
    private val payloadRepository = mockk<PayloadRepository>()
    private val skipRetryRepository = mockk<SkipRetryRepository>()
    private val eventRegistrationService = mockk<EventRegistrationService>(relaxed = true)
    private val referenceId = "df68056e-5cba-4351-9085-c37b925b8ddd"
    private val audience = "ebms-async-role-test"
    private val endpoints = listOf(
        Triple(HttpMethod.Get, "/api/payloads/$referenceId", PAYLOAD_READ_ROLE),
        Triple(HttpMethod.Post, "/api/retry/skip", RETRY_SKIP_ROLE),
        Triple(HttpMethod.Get, "/api/retry/skip", RETRY_SKIP_ROLE)
    )

    @Test
    fun `authenticated callers without the required role receives 403 Forbidden`() = withTestRoutes { server ->
        for ((method, path, requiredRole) in endpoints) {
            val otherRole = if (requiredRole == PAYLOAD_READ_ROLE) RETRY_SKIP_ROLE else PAYLOAD_READ_ROLE
            val deniedClaims = listOf(
                emptyMap(),
                mapOf("idtyp" to "app"),
                mapOf("idtyp" to "app", "roles" to emptyList<String>()),
                mapOf("idtyp" to "app", "roles" to listOf("access_as_application")),
                mapOf("idtyp" to "app", "roles" to listOf(otherRole)),
                mapOf("idtyp" to "app", "roles" to listOf(requiredRole.uppercase())),
                mapOf("idtyp" to "app", "roles" to requiredRole),
                mapOf("idtyp" to "app", "roles" to listOf(requiredRole, 42)),
                mapOf("roles" to listOf(requiredRole)),
                mapOf("idtyp" to "user", "roles" to listOf(requiredRole)),
                mapOf("idtyp" to listOf("app"), "roles" to listOf(requiredRole))
            )
            for (claims in deniedClaims) {
                val token = server.issueToken(
                    issuerId = AZURE_AD_AUTH,
                    audience = audience,
                    claims = claims
                ).serialize()
                val response = client.request(path) {
                    this.method = method
                    bearerAuth(token)
                    // Invalid input must not be processed before authorization.
                    contentType(ContentType.Application.Json)
                    setBody("not-json")
                }
                assertEquals(HttpStatusCode.Forbidden, response.status, "$method $path with $claims")
            }
        }
        verify { listOf(payloadRepository, skipRetryRepository, eventRegistrationService) wasNot Called }
    }

    @Test
    fun `missing, invalid and untrusted tokens returns 401 Unauthorized`() = withTestRoutes { server ->
        val validClaims = mapOf("idtyp" to "app", "roles" to listOf(PAYLOAD_READ_ROLE, RETRY_SKIP_ROLE))
        val tokens = listOf(
            null,
            "invalid",
            server.issueToken(issuerId = AZURE_AD_AUTH, audience = "wrong-audience", claims = validClaims).serialize(),
            server.issueToken(issuerId = "wrong-issuer", audience = audience, claims = validClaims).serialize()
        )
        for ((method, path) in endpoints) {
            for (token in tokens) {
                val response = client.request(path) {
                    this.method = method
                    if (token != null) bearerAuth(token)
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status, "$method $path")
            }
        }
        verify { listOf(payloadRepository, skipRetryRepository, eventRegistrationService) wasNot Called }
    }

    @Test
    fun `authenticated payload-read role user reaches the payload handler`() = withTestRoutes { server ->
        every { payloadRepository.getByReferenceId(any()) } returns emptyList()
        val token = server.issueToken(
            issuerId = AZURE_AD_AUTH,
            audience = audience,
            claims = mapOf("idtyp" to "app", "roles" to listOf("access_as_application", PAYLOAD_READ_ROLE))
        ).serialize()
        val response = client.request("/api/payloads/$referenceId") {
            bearerAuth(token)
        }
        assertEquals(HttpStatusCode.NotFound, response.status)
        verify(exactly = 1) { payloadRepository.getByReferenceId(any()) }
        verify { skipRetryRepository wasNot Called }
    }

    @Test
    fun `authenticated retry-skip role user reaches the skip handler`() {
        val previous = System.getProperty("EBMS_RETRY_QUEUE")
        System.setProperty("EBMS_RETRY_QUEUE", "true")
        try {
            withTestRoutes { server ->
                every { skipRetryRepository.insert(referenceId) } returns true
                val token = server.issueToken(
                    issuerId = AZURE_AD_AUTH,
                    audience = audience,
                    claims = mapOf("idtyp" to "app", "roles" to listOf("access_as_application", RETRY_SKIP_ROLE))
                ).serialize()
                val response = client.request("/api/retry/skip") {
                    method = HttpMethod.Post
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody("""["$referenceId"]""")
                }
                assertEquals(HttpStatusCode.OK, response.status)
                verify(exactly = 1) { skipRetryRepository.insert(referenceId) }
                verify { listOf(payloadRepository, eventRegistrationService) wasNot Called }
            }
        } finally {
            if (previous == null) System.clearProperty("EBMS_RETRY_QUEUE") else System.setProperty("EBMS_RETRY_QUEUE", previous)
        }
    }

    private fun withTestRoutes(block: suspend ApplicationTestBuilder.(MockOAuth2Server) -> Unit) {
        val server = MockOAuth2Server()
        server.start()
        try {
            testApplication {
                application {
                    installContentNegotiation()
                    install(Authentication) {
                        tokenValidationSupport(
                            AZURE_AD_AUTH,
                            TokenSupportConfig(
                                IssuerConfig(
                                    name = AZURE_AD_AUTH,
                                    discoveryUrl = server.wellKnownUrl(AZURE_AD_AUTH).toString(),
                                    acceptedAudience = listOf(audience)
                                )
                            )
                        )
                    }
                    routing {
                        authenticate(AZURE_AD_AUTH) {
                            getPayloads(payloadRepository, eventRegistrationService)
                            skipRetryMessages(skipRetryRepository)
                            getSkipRetryIds(skipRetryRepository)
                        }
                    }
                }
                block(server)
            }
        } finally {
            server.shutdown()
        }
    }
}
