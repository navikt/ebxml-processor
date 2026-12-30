package no.nav.emottak.ebms.validation

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.runBlocking
import no.nav.emottak.ebms.CpaRepoClient
import no.nav.emottak.ebms.TestData
import no.nav.emottak.message.exception.EbmsException
import no.nav.emottak.message.exception.SignatureValidationException
import no.nav.emottak.message.model.ErrorCode
import no.nav.emottak.message.model.Feil
import no.nav.emottak.message.model.Payload
import no.nav.emottak.message.model.PayloadMessage
import no.nav.emottak.message.model.PayloadProcessing
import no.nav.emottak.message.model.ProcessConfig
import no.nav.emottak.message.model.ValidationRequest
import no.nav.emottak.message.model.ValidationResult
import no.nav.emottak.message.xml.getDocumentBuilder
import no.nav.emottak.utils.common.model.Addressing
import no.nav.emottak.utils.common.model.Party
import no.nav.emottak.utils.common.model.PartyId
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CPAValidationServiceTest {
    private val clock = Clock.fixed(Instant.parse("2023-08-29T12:57:00Z"), ZoneOffset.UTC)
    private val validResult = ValidationResult(
        payloadProcessing = PayloadProcessing(
            getSignatureDetailsForTest(),
            byteArrayOf(),
            ProcessConfig(false, false, false, false, false, false, false, false, null, null)
        )
    )
    private val failure = ValidationResult(error = listOf(Feil(ErrorCode.DELIVERY_FAILURE, "Expired CPA")))

    @Test
    fun `expired CPA and mismatched CPA certificate retry with a verified envelope certificate`() = runBlocking {
        val mismatched = validResult.copy(
            payloadProcessing = validResult.payloadProcessing!!.copy(signingCertificate = TestData.HarBorgerEgenandel.validSignatureDetails)
        )
        for (initial in listOf(failure, mismatched)) {
            val requests = mutableListOf<ValidationRequest>()
            withService(initial, requests) { service ->
                assertEquals(validResult, service.validateIncomingMessage(message()))
                assertEquals(2, requests.size)
                assertNull(requests.first().verifiedEnvelopeCertificate)
                assertContentEquals(getSignatureDetailsForTest().certificate, requests.last().verifiedEnvelopeCertificate)
            }
        }
    }

    @Test
    fun `tampered signed attachments cannot request renewal`() = runBlocking {
        val requests = mutableListOf<ValidationRequest>()
        withService(failure, requests) { service ->
            val tampered = message().let { it.copy(payload = it.payload.copy(bytes = "tampered".toByteArray())) }
            assertFailsWith<SignatureValidationException> { service.validateIncomingMessage(tampered) }
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun `signature bypass and outgoing validation never request renewal`() = runBlocking {
        val requests = mutableListOf<ValidationRequest>()
        withService(failure, requests) { service ->
            assertFailsWith<EbmsException> { service.validateIncomingMessage(message(), checkSignature = false) }
            assertFailsWith<EbmsException> { service.validateOutgoingMessage(message()) }
            assertEquals(2, requests.size)
            requests.forEach { assertNull(it.verifiedEnvelopeCertificate) }
        }
    }

    @Test
    fun `renewal rejection is not retried again`() = runBlocking {
        val requests = mutableListOf<ValidationRequest>()
        withService(failure, requests, renewedResult = failure) { service ->
            assertFailsWith<EbmsException> { service.validateIncomingMessage(message()) }
            assertEquals(2, requests.size)
        }
    }

    private suspend fun withService(
        initial: ValidationResult,
        requests: MutableList<ValidationRequest>,
        renewedResult: ValidationResult = validResult,
        check: suspend (CPAValidationService) -> Unit
    ) {
        HttpClient(MockEngine { error("Unexpected HTTP request") }).use { http ->
            val client = object : CpaRepoClient({ http }) {
                override suspend fun postValidate(requestId: String, validationRequest: ValidationRequest): ValidationResult {
                    requests.add(validationRequest)
                    return if (requests.size == 1 || validationRequest.verifiedEnvelopeCertificate == null) initial else renewedResult
                }
            }
            check(CPAValidationService(client, clock))
        }
    }

    private fun message() = PayloadMessage(
        requestId = "request",
        messageId = "message",
        conversationId = "conversation",
        cpaId = "cpa",
        addressing = Addressing(
            Party(listOf(PartyId("HER", "79768")), "KontrollUtbetaler"),
            Party(listOf(PartyId("HER", "8141253")), "Behandler"),
            "BehandlerKrav",
            "OppgjorsMelding"
        ),
        document = getDocumentBuilder().parse(javaClass.getResourceAsStream("/oppgjørsmelding/2023_08_29T12_56_58_328.xml")),
        payload = Payload(
            javaClass.getResourceAsStream("/oppgjørsmelding/2023_08_29T12_56_58_328.p7m")!!.readAllBytes(),
            "application/pkcs7-mime",
            "3CTGI8UKUKU4.ADHEUDMDCY3Q3@speare.no"
        ),
        duplicateElimination = true
    )
}
