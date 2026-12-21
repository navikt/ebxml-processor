package no.nav.emottak.ebms.async

import com.nimbusds.jwt.SignedJWT
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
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

const val ENDPOINT = "/api/retry/skip"

class SkipRetryMessagesTest : DescribeSpec({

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
                        skipRetryMessages(skipRetryRepository)
                        getSkipRetryIds(skipRetryRepository)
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

    describe("Authentication tests") {

        it("Should return 401 Unauthorized if access token is missing (POST)") {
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

        it("Should return 401 Unauthorized if access token is invalid (GET)") {
            withTestApp { httpClient ->
                val httpResponse = httpClient.getWithAuth(ENDPOINT, getToken, audience = invalidAudience)
                httpResponse.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        // TODO: Fjern .config(enabled = false) når roller i yaml-filene har blitt rullet ut i dev og prod:
        it("Should return 403 Forbidden if required role is not present (POST)").config(enabled = false) {
            withTestApp { httpClient ->
                val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, role = "invalid-role")
                httpResponse.status shouldBe HttpStatusCode.Forbidden
            }
        }

        // TODO: Fjern .config(enabled = false) når roller i yaml-filene har blitt rullet ut i dev og prod:
        it("Should return 403 Forbidden if required role is not present (GET)").config(enabled = false) {
            withTestApp { httpClient ->
                val httpResponse = httpClient.getWithAuth(ENDPOINT, getToken, role = "invalid-role")
                httpResponse.status shouldBe HttpStatusCode.Forbidden
            }
        }
    }

    describe("Inserting requestIds (POST)") {

        it("Should insert valid requestId") {
            withTestApp { httpClient ->
                val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = listOf(Uuid.random().toString()))
                httpResponse.status shouldBe HttpStatusCode.OK
                val response: SkipRetryResponseDto = httpResponse.body()
                response.invalidRequestIds.size shouldBe 0
                response.alreadySkippingIds.size shouldBe 0
            }
        }

        it("Should insert requestIds, and return list of invalid requestIds and already existing requestIds") {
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

        it("Should return BadRequest when empty list is sent") {
            withTestApp { httpClient ->
                val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = listOf())
                httpResponse.status shouldBe HttpStatusCode.BadRequest
            }
        }

        it("Should return BadRequest when no post data is sent") {
            withTestApp { httpClient ->
                val httpResponse = httpClient.postWithAuth(ENDPOINT, getToken)
                httpResponse.status shouldBe HttpStatusCode.BadRequest
            }
        }

        it("Should insert identical requestId once") {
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
    }

    describe("Getting requestIds (GET)") {

        it("Should get all requestIds") {
            withTestApp { httpClient ->
                val payload = listOf(Uuid.random().toString(), Uuid.random().toString(), Uuid.random().toString())
                val insertResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = payload)
                insertResponse.status shouldBe HttpStatusCode.OK
                val dto: SkipRetryResponseDto = insertResponse.body()
                dto.invalidRequestIds.size shouldBe 0
                dto.alreadySkippingIds.size shouldBe 0

                val getResponse = httpClient.getWithAuth(ENDPOINT, getToken)
                getResponse.status shouldBe HttpStatusCode.OK
                val requestIdList: List<String> = getResponse.body()
                requestIdList.size shouldBe 3
                requestIdList shouldContainExactlyInAnyOrder payload
            }
        }

        it("Should get empty list if there's no messages in skip-table") {
            withTestApp { httpClient ->
                val getResponse = httpClient.getWithAuth(ENDPOINT, getToken)
                getResponse.status shouldBe HttpStatusCode.OK
                val requestIdList: List<String> = getResponse.body()
                requestIdList.size shouldBe 0
            }
        }

        it("GET should not remove any requestIds") {
            withTestApp { httpClient ->
                val insertResponse = httpClient.postWithAuth(ENDPOINT, getToken, payload = listOf(Uuid.random().toString()))
                insertResponse.status shouldBe HttpStatusCode.OK
                val dto: SkipRetryResponseDto = insertResponse.body()
                dto.invalidRequestIds.size shouldBe 0
                dto.alreadySkippingIds.size shouldBe 0

                val getResponse1 = httpClient.getWithAuth(ENDPOINT, getToken)
                getResponse1.status shouldBe HttpStatusCode.OK
                val requestIdList1: List<String> = getResponse1.body()
                requestIdList1.size shouldBe 1

                val getResponse2 = httpClient.getWithAuth(ENDPOINT, getToken)
                getResponse2.status shouldBe HttpStatusCode.OK
                val requestIdList2: List<String> = getResponse2.body()
                requestIdList2.size shouldBe 1
                requestIdList1 shouldContainExactlyInAnyOrder requestIdList2
            }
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

suspend fun HttpClient.getWithAuth(
    url: String,
    getToken: (String, String) -> SignedJWT,
    audience: String = AuthConfig.getScope(),
    role: String = RETRY_SKIP_ROLE
): io.ktor.client.statement.HttpResponse =
    this.get(url) {
        header(HttpHeaders.Authorization, "Bearer ${getToken(audience, role).serialize()}")
    }
