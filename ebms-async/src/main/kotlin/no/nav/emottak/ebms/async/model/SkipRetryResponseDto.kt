package no.nav.emottak.ebms.async.model

import kotlinx.serialization.Serializable

@Serializable
data class SkipRetryResponseDto(
    val invalidRequestIds: List<String>,
    val alreadySkippingIds: List<String>
)
