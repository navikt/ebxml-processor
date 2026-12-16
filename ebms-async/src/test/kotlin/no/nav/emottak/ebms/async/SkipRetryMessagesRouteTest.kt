package no.nav.emottak.ebms.async

import com.nimbusds.jwt.SignedJWT
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import no.nav.emottak.ebms.async.model.SkipRetryResponseDto
import no.nav.emottak.ebms.async.persistence.Database
import no.nav.emottak.ebms.async.persistence.repository.SkipRetryRepository
import no.nav.emottak.util.jsonLenient
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.token.support.v3.tokenValidationSupport
import org.testcontainers.containers.PostgreSQLContainer
import kotlin.use
import kotlin.uuid.Uuid
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation

const val ENDPOINT = "/api/retry/incoming/skip"

class SkipRetryMessagesTest : StringSpec({

    lateinit var mockOAuth2Server: MockOAuth2Server
    val getToken: (String, String) -> SignedJWT = { audience: String, role: String ->
        mockOAuth2Server.issueToken(
            issuerId = AZURE_AD_AUTH,
            audience = audience,
            subject = "testApplication",
            claims = mapOf("idtyp" to "app", "roles" to listOf("access_as_application", role))
        )
    }
    val invalidAudience = "api://dev-fss.team-emottak.some-other-service/.default"

    lateinit var dbContainer: PostgreSQLContainer<Nothing>
    lateinit var db: Database
    lateinit var skipRetryRepository: SkipRetryRepository

    beforeSpec {
        mockOAuth2Server = MockOAuth2Server().also { it.start(port = 3344) }
        dbContainer = ebmsPostgres()
        dbContainer.start()
        db = Database(dbContainer.testConfiguration())
        db.migrate(db.dataSource)
        skipRetryRepository = SkipRetryRepository(db)
        System.setProperty("EBMS_RETRY_QUEUE", "true")
    }

    afterSpec {
        db.dataSource.close()
        dbContainer.stop()
        mockOAuth2Server.shutdown()
    }

    afterEach {
        db.dataSource.connection.use { conn ->
            conn.createStatement().execute("DELETE FROM skip_retry")
        }
    }

    val withTestApp = fun (testBlock: suspend (HttpClient) -> Unit) {
        testApplication {
            application {
                install(ServerContentNegotiation) {
                    jsonLenient()
                }
                install(Authentication) {
                    tokenValidationSupport(AZURE_AD_AUTH, AuthConfig.getTokenSupportConfig())
                }
                routing {
                    authenticate(AZURE_AD_AUTH) {
                        skipIncomingRetryMessages(skipRetryRepository)
                    }
                }
            }
            val httpClient = createClient {
                install(ClientContentNegotiation) {
                    json()
                }
            }
            testBlock(httpClient)
        }
    }

    "Should return 401 Unauthorized if access token is missing" {
        withTestApp { httpClient ->
            val requestId = Uuid.random().toString()
            skipRetryRepository.insert(requestId)
            val httpResponse = httpClient.post(ENDPOINT) {
                setBody(listOf<String>())
                contentType(ContentType.Application.Json)
            }
            httpResponse.status shouldBe HttpStatusCode.Unauthorized
        }
    }

    "Should return 401 Unauthorized if access token is invalid" {
        withTestApp { httpClient ->
            val requestId = Uuid.random().toString()
            val inserted = skipRetryRepository.insert(requestId)
            inserted shouldBe true
            val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, invalidAudience, payload = listOf(requestId))
            httpResponse.status shouldBe HttpStatusCode.Unauthorized
        }
    }

    // TODO: Fjern .config(enabled = false) når roller i yaml-filene har blitt rullet ut i dev og prod:
    "Should return 403 Forbidden if required role is not present".config(enabled = false) {
        withTestApp { httpClient ->
            val requestId = Uuid.random().toString()
            val inserted = skipRetryRepository.insert(requestId)
            inserted shouldBe true
            val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, role = "invalid-role", payload = listOf(requestId))
            httpResponse.status shouldBe HttpStatusCode.Forbidden
        }
    }

    "Should insert valid requestId" {
        withTestApp { httpClient ->
            val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = listOf(Uuid.random().toString()))
            httpResponse.status shouldBe HttpStatusCode.OK
            val response: SkipRetryResponseDto = httpResponse.body()
            response.invalidRequestIds.size shouldBe 0
            response.alreadySkippingIds.size shouldBe 0
        }
    }

    "Should insert requestIds, and return list of invalid requestIds and already existing requestIds" {
        withTestApp { httpClient ->
            val requestId1 = Uuid.random().toString()
            skipRetryRepository.insert(requestId1)
            val requestId2 = Uuid.random().toString()
            val requestId3 = "not-uuid"
            val requestId4 = Uuid.random().toString()

            val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = listOf(requestId1, requestId2, requestId3, requestId4))
            httpResponse.status shouldBe HttpStatusCode.OK

            val response: SkipRetryResponseDto = httpResponse.body()
            response.invalidRequestIds.size shouldBe 1
            response.alreadySkippingIds.size shouldBe 1
            response.invalidRequestIds shouldContain requestId3
            response.alreadySkippingIds shouldContain requestId1
        }
    }

    "Should return BadRequest when empty list is sent" {
        withTestApp { httpClient ->
            val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = listOf())
            httpResponse.status shouldBe HttpStatusCode.BadRequest
        }
    }

    "Should return BadRequest when no post data is sent" {
        withTestApp { httpClient ->
            val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken)
            httpResponse.status shouldBe HttpStatusCode.BadRequest
        }
    }

    "Should insert identical requestId once" {
        withTestApp { httpClient ->
            val requestId = Uuid.random().toString()

            val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = listOf(requestId, requestId))
            httpResponse.status shouldBe HttpStatusCode.OK

            val response: SkipRetryResponseDto = httpResponse.body()
            response.invalidRequestIds.size shouldBe 0
            response.alreadySkippingIds.size shouldBe 1
            response.alreadySkippingIds shouldContain requestId
        }
    }
})

suspend fun HttpClient.postWithAuth(
    url: String,
    getToken: (String, String) -> SignedJWT,
    audience: String = AuthConfig.getScope(),
    role: String = RETRY_SKIP_ROLE,
    payload: List<String>? = null
): io.ktor.client.statement.HttpResponse {
    return this.post(url) {
        header(
            "Authorization",
            "Bearer ${getToken(audience, role).serialize()}"
        )
        if (payload != null) { setBody(Json.encodeToString(payload)) }
        contentType(ContentType.Application.Json)
    }
}
