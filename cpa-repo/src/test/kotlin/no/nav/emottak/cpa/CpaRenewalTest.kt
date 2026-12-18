package no.nav.emottak.cpa

import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import no.nav.emottak.cpa.nhn.adresseregisteret.model.Certificate
import no.nav.emottak.cpa.persistence.CPARepository
import no.nav.emottak.cpa.persistence.PreferredSource
import no.nav.emottak.cpa.persistence.gammel.PartnerRepository
import no.nav.emottak.cpa.util.EventRegistrationService
import no.nav.emottak.cpa.validation.AdresseregisterValidator
import no.nav.emottak.message.exception.CertificateValidationException
import no.nav.emottak.message.model.ProcessConfig
import no.nav.emottak.message.model.ValidationRequest
import no.nav.emottak.message.model.ValidationResult
import no.nav.emottak.util.createX509Certificate
import no.nav.emottak.util.jsonLenient
import org.junit.jupiter.api.Test
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.CollaborationProtocolAgreement
import java.time.Instant
import java.util.Base64
import java.util.Date
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CpaRenewalTest {
    private val request = createValidValidationRequest()
    private val original = TestUtil.createValidTestCPA()
    private val partner = original.getPartyInfoByTypeAndID("HER", "8141253")
    private val nav = original.getPartyInfoByTypeAndID("HER", "79768")
    private val replacementSigning = nav.getCertificateForSignatureValidation("KontrollUtbetaler", "BehandlerKrav", "Svarmelding").certificate
    private val replacementEncryption = nav.getCertificateForEncryption()

    @Test
    fun `expired CPA is cloned and persisted with AR certificates and bounded validity`() {
        original.end = Date.from(Instant.now().minusSeconds(60))
        val before = original.asText()
        checkRenewal(request.copy(verifiedEnvelopeCertificate = replacementSigning)) { result, repository, _ ->
            assertTrue(result.valid(), "${result.error}")
            val saved = slot<CPARepository.CpaDbEntry>()
            verify(exactly = 1) { repository.updateOrInsert(capture(saved)) }
            val renewed = assertNotNull(saved.captured.cpa)
            assertEquals(original.cpaid, renewed.cpaid)
            assertEquals(original.start, renewed.start)
            assertEquals(
                minOf(createX509Certificate(replacementSigning).notAfter, createX509Certificate(replacementEncryption).notAfter),
                renewed.end
            )
            assertEquals(before, original.asText())
            val roundTripped = unmarshal(renewed.asText(), CollaborationProtocolAgreement::class.java)
            val renewedPartner = roundTripped.getPartyInfoByTypeAndID("HER", "8141253")
            assertContentEquals(replacementEncryption, renewedPartner.getCertificateForEncryption())
            assertContentEquals(replacementSigning, assertNotNull(result.payloadProcessing).signingCertificate.certificate)
            assertContentEquals(
                replacementSigning,
                renewedPartner.getCertificateForSignatureValidation("Behandler", "BehandlerKrav", "OppgjorsMelding").certificate
            )
            val reply = request.copy(
                addressing = request.addressing.copy(
                    to = request.addressing.from,
                    from = request.addressing.to,
                    action = "Svarmelding"
                )
            )
            assertEquals(
                partner.getReceiveEmailAddress(reply),
                renewedPartner.getReceiveEmailAddress(reply)
            )
            assertEquals(partner.getReceiveHttpEndpoint(reply), renewedPartner.getReceiveHttpEndpoint(reply))
            assertContentEquals(replacementEncryption, roundTripped.getPartyInfoByTypeAndID("HER", "79768").getCertificateForEncryption())
            assertEquals("nav:qass:35065", result.latestCpa)
        }
    }

    @Test
    fun `certificate mismatch renews a CPA which has not expired`() {
        checkRenewal(request.copy(verifiedEnvelopeCertificate = replacementSigning)) { result, repository, _ ->
            assertTrue(result.valid(), "${result.error}")
            verify(exactly = 1) { repository.updateOrInsert(any()) }
        }
    }

    @Test
    fun `shared signing and encryption certificate references are split when AR supplies separate certificates`() {
        val shared = partner.docExchange.first().ebXMLSenderBinding!!.senderNonRepudiation!!.signingCertificateRef.certId
        partner.collaborationRole.flatMap { it.applicationCertificateRef }.forEach { it.certId = shared }
        checkRenewal(request.copy(verifiedEnvelopeCertificate = replacementSigning)) { result, repository, _ ->
            assertTrue(result.valid(), "${result.error}")
            val saved = slot<CPARepository.CpaDbEntry>()
            verify { repository.updateOrInsert(capture(saved)) }
            val renewed = unmarshal(assertNotNull(saved.captured.cpa).asText(), CollaborationProtocolAgreement::class.java)
            val renewedPartner = renewed.getPartyInfoByTypeAndID("HER", "8141253")
            assertContentEquals(replacementEncryption, renewedPartner.getCertificateForEncryption())
            assertContentEquals(
                replacementSigning,
                renewedPartner.getCertificateForSignatureValidation("Behandler", "BehandlerKrav", "OppgjorsMelding").certificate
            )
        }
    }

    @Test
    fun `valid CPA with matching certificate does not consult AR or write to the repository`() {
        val signing = partner.getCertificateForSignatureValidation("Behandler", "BehandlerKrav", "OppgjorsMelding").certificate
        checkRenewal(request.copy(verifiedEnvelopeCertificate = signing)) { result, repository, ar ->
            assertTrue(result.valid(), "${result.error}")
            verify(exactly = 0) { repository.updateOrInsert(any()) }
            coVerify(exactly = 0) { ar.getSigningCertificate(any()) }
        }
    }

    @Test
    fun `AR mismatch and invalid replacement certificates never persist a CPA`() {
        for (invalidCertificate in listOf(false, true)) {
            checkRenewal(
                request.copy(verifiedEnvelopeCertificate = replacementSigning),
                arSigning = if (invalidCertificate) replacementSigning else replacementEncryption,
                invalidCertificate = invalidCertificate
            ) { result, repository, _ ->
                assertFalse(result.valid())
                verify(exactly = 0) { repository.updateOrInsert(any()) }
            }
        }
    }

    @Test
    fun `renewal cannot bypass CPA permissions or a future start date`() {
        val invalidRole = request.copy(addressing = request.addressing.copy(from = request.addressing.from.copy(role = "Unknown")))
        for (validationRequest in listOf(invalidRole, request)) {
            if (validationRequest == request) original.start = Date.from(Instant.now().plusSeconds(3600))
            checkRenewal(validationRequest.copy(verifiedEnvelopeCertificate = replacementSigning)) { result, repository, ar ->
                assertFalse(result.valid())
                verify(exactly = 0) { repository.updateOrInsert(any()) }
                coVerify(exactly = 0) { ar.getSigningCertificate(any()) }
            }
        }
    }

    @Test
    fun `without signature proof or active AR an expired CPA remains invalid`() {
        original.end = Date.from(Instant.now().minusSeconds(60))
        for (active in listOf(true, false)) {
            checkRenewal(
                request.copy(verifiedEnvelopeCertificate = replacementSigning.takeUnless { active }),
                active = active
            ) { result, repository, ar ->
                assertFalse(result.valid())
                verify(exactly = 0) { repository.updateOrInsert(any()) }
                coVerify(exactly = 0) { ar.getSigningCertificate(any()) }
            }
        }
    }

    private fun checkRenewal(
        validationRequest: ValidationRequest,
        arSigning: ByteArray = replacementSigning,
        invalidCertificate: Boolean = false,
        active: Boolean = true,
        check: (ValidationResult, CPARepository, AdresseregisterValidator) -> Unit
    ) = testApplication {
        val repository = mockk<CPARepository>(relaxed = true)
        every { repository.findCpaWithPreferredSource(request.cpaId) } returns
            CPARepository.CpaAndPreferredSource(original, Instant.now(), PreferredSource.CPA)
        every { repository.getProcessConfig(any(), any(), any()) } returns ProcessConfig(
            false, false, false, false, false, false, false, false, null, null
        )
        val validator = mockk<no.nav.emottak.validering.sertifikat.SertifikatValidator>(relaxed = true)
        if (invalidCertificate) {
            coEvery { validator.validateCertificate(createX509Certificate(replacementEncryption)) } throws
                CertificateValidationException("revoked")
        }
        val ar = mockk<AdresseregisterValidator>()
        every { ar.cpapiActive } returns active
        coEvery { ar.getSigningCertificate("8141253") } returns Certificate(certificateValue = Base64.getEncoder().encodeToString(arSigning))
        coEvery { ar.getEncryptionCertificate("8141253") } returns Certificate(certificateValue = Base64.getEncoder().encodeToString(replacementEncryption))
        application {
            install(io.ktor.server.plugins.contentnegotiation.ContentNegotiation) { jsonLenient() }
            routing {
                validateCpa(repository, mockk<PartnerRepository>(relaxed = true), mockk<EventRegistrationService>(relaxed = true), validator, ar)
            }
        }
        val client = createClient { install(ContentNegotiation) { jsonLenient() } }
        val response = client.post("/cpa/validate/renewal-test") {
            contentType(ContentType.Application.Json)
            setBody(validationRequest)
        }
        check(response.body(), repository, ar)
    }
}
