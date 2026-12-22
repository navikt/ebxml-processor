package no.nav.emottak.cpa.validation

import no.nav.emottak.cpa.configuration.ValidRoles
import no.nav.emottak.cpa.feil.CpaValidationException
import no.nav.emottak.cpa.feil.HerServicePermissionDeniedException
import no.nav.emottak.cpa.isSignalMessage
import no.nav.emottak.cpa.persistence.HerServiceAuthorizationRepository
import no.nav.emottak.cpa.validateIncomingRoles
import no.nav.emottak.cpa.validateServiceAction
import no.nav.emottak.message.ebxml.PartyTypeEnum
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.ValidationRequest

class HerServiceAuthorizationService(
    private val repository: HerServiceAuthorizationRepository,
    private val validRoles: ValidRoles = no.nav.emottak.cpa.configuration.validRoles
) {
    fun authorize(request: ValidationRequest) {
        request.validateServiceAction(validRoles)
        if (request.isSignalMessage()) return
        if (request.direction == Direction.IN) {
            request.validateIncomingRoles(validRoles)
        }
        val externalParty = when (request.direction) {
            Direction.IN -> request.addressing.from
            Direction.OUT -> request.addressing.to
        }
        val identifiers = externalParty.partyId.filter { it.type == PartyTypeEnum.HER.type }
        if (identifiers.size != 1) {
            throw CpaValidationException("Melding må ha nøyaktig én HER-ID for samhandler, fant ${identifiers.size}")
        }
        val value = identifiers.single().value
        val herId = value.takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } }
            ?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw CpaValidationException("Samhandlerens HER-ID er ikke et gyldig positivt heltall", recoverable = false)
        if (!repository.hasService(herId, request.addressing.service)) {
            throw HerServicePermissionDeniedException(herId, request.addressing.service)
        }
    }
}
