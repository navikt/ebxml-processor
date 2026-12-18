package no.nav.emottak.cpa.validation

import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import no.nav.emottak.cpa.configuration.ValidRoles
import no.nav.emottak.cpa.feil.CpaValidationException
import no.nav.emottak.cpa.feil.HerServicePermissionDeniedException
import no.nav.emottak.cpa.persistence.HerServiceAuthorizationRepository
import no.nav.emottak.message.ebxml.EbXMLConstants.ACKNOWLEDGMENT_ACTION
import no.nav.emottak.message.ebxml.EbXMLConstants.EBMS_SERVICE_URI
import no.nav.emottak.message.ebxml.EbXMLConstants.MESSAGE_ERROR_ACTION
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.ErrorCode
import no.nav.emottak.message.model.ValidationRequest
import no.nav.emottak.utils.common.model.Addressing
import no.nav.emottak.utils.common.model.Party
import no.nav.emottak.utils.common.model.PartyId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HerServiceAuthorizationServiceTest {
    private val repository = mockk<HerServiceAuthorizationRepository>()
    private val authorization = HerServiceAuthorizationService(repository, ValidRoles.load())
    private val partnerHerId = 8141253L
    private val navHerId = 79768L

    @Test
    fun `incoming checks sender grant and outgoing checks recipient grant without requiring NAV grant`() {
        every { repository.hasService(partnerHerId, "Sykmelding") } returns true
        Direction.entries.forEach { authorization.authorize(request(it)) }
        verify(exactly = 2) { repository.hasService(partnerHerId, "Sykmelding") }
        verify(exactly = 0) { repository.hasService(navHerId, any()) }
    }

    @Test
    fun `missing grant is a recoverable delivery failure identifying HER and service`() {
        every { repository.hasService(partnerHerId, "Sykmelding") } returns false
        Direction.entries.forEach { direction ->
            val exception = assertThrows<HerServicePermissionDeniedException> {
                authorization.authorize(request(direction))
            }
            assertEquals(partnerHerId, exception.herId)
            assertEquals("Sykmelding", exception.service)
            assertEquals(ErrorCode.DELIVERY_FAILURE, exception.feil.single().code)
            assertTrue(exception.isRecoverable())
            assertTrue(exception.message.orEmpty().contains(partnerHerId.toString()))
            assertTrue(exception.message.orEmpty().contains("Sykmelding"))
        }
    }

    @Test
    fun `grant changes are checked on each attempt and do not authorize another HER`() {
        every { repository.hasService(partnerHerId, "Sykmelding") } returnsMany listOf(true, false, true)
        every { repository.hasService(partnerHerId + 1, "Sykmelding") } returns false
        val request = request(Direction.IN)
        authorization.authorize(request)
        assertThrows<HerServicePermissionDeniedException> { authorization.authorize(request) }
        authorization.authorize(request)
        assertThrows<HerServicePermissionDeniedException> {
            authorization.authorize(withPartnerIds(request, listOf(PartyId("HER", (partnerHerId + 1).toString()))))
        }
        verify(exactly = 3) { repository.hasService(partnerHerId, "Sykmelding") }
    }

    @Test
    fun `grant for one service does not authorize another globally valid service`() {
        every { repository.hasService(partnerHerId, "Sykmelding") } returns true
        every { repository.hasService(partnerHerId, "Legemelding") } returns false
        val request = request(Direction.IN)
        authorization.authorize(request)
        val exception = assertThrows<HerServicePermissionDeniedException> {
            authorization.authorize(
                request.copy(
                    addressing = request.addressing.copy(
                        service = "Legemelding",
                        action = "Legeerklaring",
                        from = request.addressing.from.copy(role = "Lege"),
                        to = request.addressing.to.copy(role = "Nav")
                    )
                )
            )
        }
        assertEquals("Legemelding", exception.service)
    }

    @Test
    fun `a service grant cannot make unknown or wrong-direction service actions valid`() {
        Direction.entries.forEach { direction ->
            val request = request(direction)
            for ((service, action) in listOf(
                "Unknown" to request.addressing.action,
                "Sykmelding" to "Unknown",
                "Sykmelding" to if (direction == Direction.IN) "Svar" else "Registrering",
                EBMS_SERVICE_URI to "Unknown"
            )) {
                val exception = assertThrows<CpaValidationException> {
                    authorization.authorize(request.copy(addressing = request.addressing.copy(service = service, action = action)))
                }
                assertFalse(exception.isRecoverable())
            }
        }
        verify { repository wasNot Called }
    }

    @Test
    fun `a service grant cannot authorize invalid incoming role combinations`() {
        val request = request(Direction.IN)
        for (addressing in listOf(
            request.addressing.copy(from = request.addressing.from.copy(role = "Lege")),
            request.addressing.copy(to = request.addressing.to.copy(role = "Nav")),
            request.addressing.copy(
                from = request.addressing.from.copy(role = "Saksbehandler"),
                to = request.addressing.to.copy(role = "Sykmelder")
            )
        )) {
            assertThrows<CpaValidationException> { authorization.authorize(request.copy(addressing = addressing)) }
        }
        verify { repository wasNot Called }
    }

    @Test
    fun `outgoing roles remain resolved by existing catalogue logic rather than request roles`() {
        every { repository.hasService(partnerHerId, "Sykmelding") } returns true
        val request = request(Direction.OUT)
        authorization.authorize(
            request.copy(
                addressing = request.addressing.copy(
                    from = request.addressing.from.copy(role = "Unresolved"),
                    to = request.addressing.to.copy(role = "Unresolved")
                )
            )
        )
        verify(exactly = 1) { repository.hasService(partnerHerId, "Sykmelding") }
    }

    @Test
    fun `recognized signals bypass business grants and partner HER parsing in both directions`() {
        Direction.entries.forEach { direction ->
            listOf(ACKNOWLEDGMENT_ACTION, MESSAGE_ERROR_ACTION).forEach { action ->
                val request = request(direction)
                authorization.authorize(
                    request.copy(
                        addressing = request.addressing.copy(
                            service = EBMS_SERVICE_URI,
                            action = action,
                            from = Party(emptyList(), "Unresolved"),
                            to = Party(emptyList(), "Unresolved")
                        )
                    )
                )
            }
        }
        verify { repository wasNot Called }
    }

    @Test
    fun `signal action names under a business service are not exempt`() {
        listOf(ACKNOWLEDGMENT_ACTION, MESSAGE_ERROR_ACTION).forEach { action ->
            val request = request(Direction.IN)
            assertThrows<CpaValidationException> {
                authorization.authorize(request.copy(addressing = request.addressing.copy(action = action)))
            }
        }
        verify { repository wasNot Called }
    }

    @Test
    fun `missing and multiple partner HER identifiers are rejected before grant lookup`() {
        Direction.entries.forEach { direction ->
            for (identifiers in listOf(
                emptyList(),
                listOf(PartyId("ENH", "123456789")),
                listOf(PartyId("HER", partnerHerId.toString()), PartyId("HER", (partnerHerId + 1).toString())),
                listOf(PartyId("HER", partnerHerId.toString()), PartyId("HER", partnerHerId.toString()))
            )) {
                assertThrows<CpaValidationException> {
                    authorization.authorize(withPartnerIds(request(direction), identifiers))
                }
            }
        }
        verify { repository wasNot Called }
    }

    @Test
    fun `malformed nonpositive and overflowing partner HER values are rejected before grant lookup`() {
        Direction.entries.forEach { direction ->
            listOf("", " ", "abc", "1.5", "-1", "0", "000", "+1", " 123", "123 ", "9223372036854775808", "\u0661").forEach { value ->
                assertThrows<CpaValidationException> {
                    authorization.authorize(withPartnerIds(request(direction), listOf(PartyId("HER", value))))
                }
            }
        }
        verify { repository wasNot Called }
    }

    @Test
    fun `other identifiers do not make a single numeric HER ambiguous`() {
        every { repository.hasService(partnerHerId, "Sykmelding") } returns true
        Direction.entries.forEach { direction ->
            authorization.authorize(
                withPartnerIds(request(direction), listOf(PartyId("ENH", "123456789"), PartyId("HER", "0$partnerHerId")))
            )
        }
        verify(exactly = 2) { repository.hasService(partnerHerId, "Sykmelding") }
    }

    @Test
    fun `repository failure is propagated unchanged instead of being treated as permission denial`() {
        val failure = IllegalStateException("Database unavailable")
        every { repository.hasService(partnerHerId, "Sykmelding") } throws failure
        Direction.entries.forEach { direction ->
            assertSame(failure, assertThrows<IllegalStateException> { authorization.authorize(request(direction)) })
        }
    }

    private fun request(direction: Direction): ValidationRequest {
        val partner = Party(listOf(PartyId("HER", partnerHerId.toString())), "Sykmelder")
        val nav = Party(listOf(PartyId("HER", navHerId.toString())), "Saksbehandler")
        return ValidationRequest(
            direction = direction,
            messageId = "message",
            conversationId = "conversation",
            cpaId = "cpa",
            addressing = Addressing(
                from = if (direction == Direction.IN) partner else nav,
                to = if (direction == Direction.IN) nav else partner,
                service = "Sykmelding",
                action = if (direction == Direction.IN) "Registrering" else "Svar"
            )
        )
    }

    private fun withPartnerIds(request: ValidationRequest, identifiers: List<PartyId>): ValidationRequest =
        request.copy(
            addressing = when (request.direction) {
                Direction.IN -> request.addressing.copy(from = request.addressing.from.copy(partyId = identifiers))
                Direction.OUT -> request.addressing.copy(to = request.addressing.to.copy(partyId = identifiers))
            }
        )
}
