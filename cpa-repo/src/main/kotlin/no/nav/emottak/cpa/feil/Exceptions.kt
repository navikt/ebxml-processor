package no.nav.emottak.cpa.feil

import no.nav.emottak.message.exception.EbmsException
import no.nav.emottak.message.model.ErrorCode
import org.oasis_open.committees.ebxml_msg.schema.msg_header_2_0.SeverityType

open class CpaValidationException(
    message: String,
    errorCode: ErrorCode = ErrorCode.DELIVERY_FAILURE,
    severity: String = SeverityType.ERROR.value()!!,
    exception: Exception? = null,
    recoverable: Boolean = true
) : EbmsException(
    message = message,
    errorCode = errorCode,
    severity = severity,
    recoverable = recoverable,
    cause = exception
)

open class SecurityException(
    message: String,
    errorCode: ErrorCode = ErrorCode.SECURITY_FAILURE,
    severity: String = SeverityType.ERROR.value()!!,
    exception: java.lang.Exception? = null
) : EbmsException(
    message = message,
    errorCode = errorCode,
    severity = severity,
    cause = exception
)

class HerServicePermissionDeniedException(val herId: Long, val service: String) :
    CpaValidationException("HER $herId mangler tilgang til service $service", recoverable = true)

open class PartnerNotFoundException(
    message: String,
    exception: java.lang.Exception? = null
) : Exception(message, exception)

open class MultiplePartnerException(
    message: String,
    exception: java.lang.Exception? = null
) : Exception(message, exception)
