package no.nav.emottak.message.exception

import no.nav.emottak.message.model.ErrorCode
import no.nav.emottak.message.model.Feil
import no.nav.emottak.message.model.ValidationResult
import org.oasis_open.committees.ebxml_msg.schema.msg_header_2_0.SeverityType

private const val ERROR_MSG = "Fant ikke CPA med ID:"

class CpaNotFoundException(validationResult: ValidationResult) : EbmsException(
    message = validationResult.error!!.findDescription()!!,
    errorCode = ErrorCode.SECURITY_FAILURE,
    severity = SeverityType.ERROR.value()!!,
    recoverable = true
)

fun ValidationResult.isCpaNotFoundException(): Boolean {
    if (this.error.isNullOrEmpty()) return false
    return this.error.findDescription() != null
}

private fun List<Feil>.findDescription(): String? {
    for (feil in this) {
        if (feil.descriptionText.contains(ERROR_MSG)) return feil.descriptionText
    }
    return null
}
