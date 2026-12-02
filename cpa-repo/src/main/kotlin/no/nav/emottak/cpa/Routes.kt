package no.nav.emottak.cpa

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authentication
import io.ktor.server.html.respondHtml
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import no.nav.emottak.cpa.auth.AZURE_AD_AUTH
import no.nav.emottak.cpa.configuration.ValidRoles
import no.nav.emottak.cpa.configuration.validRoles
import no.nav.emottak.cpa.feil.CpaValidationException
import no.nav.emottak.cpa.feil.MultiplePartnerException
import no.nav.emottak.cpa.feil.PartnerNotFoundException
import no.nav.emottak.cpa.persistence.CPARepository
import no.nav.emottak.cpa.persistence.PreferredSource
import no.nav.emottak.cpa.persistence.gammel.PartnerRepository
import no.nav.emottak.cpa.util.EventRegistrationService
import no.nav.emottak.cpa.validation.AdresseregisterValidator
import no.nav.emottak.cpa.validation.MessageDirection
import no.nav.emottak.cpa.validation.partyInfoHasRoleServiceActionCombo
import no.nav.emottak.cpa.validation.renewCpa
import no.nav.emottak.cpa.validation.validate
import no.nav.emottak.message.ebxml.EbXMLConstants.ACKNOWLEDGMENT_ACTION
import no.nav.emottak.message.ebxml.EbXMLConstants.EBMS_SERVICE_URI
import no.nav.emottak.message.ebxml.EbXMLConstants.MESSAGE_ERROR_ACTION
import no.nav.emottak.message.ebxml.PartyTypeEnum
import no.nav.emottak.message.exception.CertificateValidationException
import no.nav.emottak.message.exception.EbmsException
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.EmailAddress
import no.nav.emottak.message.model.ErrorCode
import no.nav.emottak.message.model.Feil
import no.nav.emottak.message.model.MessagingCharacteristicsRequest
import no.nav.emottak.message.model.MessagingCharacteristicsResponse
import no.nav.emottak.message.model.PayloadProcessing
import no.nav.emottak.message.model.SignatureDetails
import no.nav.emottak.message.model.SignatureDetailsRequest
import no.nav.emottak.message.model.ValidationRequest
import no.nav.emottak.message.model.ValidationResult
import no.nav.emottak.message.xml.xmlMarshaller
import no.nav.emottak.util.createX509Certificate
import no.nav.emottak.util.decodeBase64
import no.nav.emottak.util.isMoreThanXMinutesAgo
import no.nav.emottak.util.marker
import no.nav.emottak.utils.common.model.Addressing
import no.nav.emottak.utils.common.model.EbmsProcessing
import no.nav.emottak.utils.environment.getEnvVar
import no.nav.emottak.utils.kafka.model.EventDataType
import no.nav.emottak.utils.kafka.model.EventType
import no.nav.emottak.utils.serialization.toEventDataJson
import no.nav.emottak.validering.sertifikat.SertifikatValidator
import no.nav.security.token.support.v3.TokenValidationContextPrincipal
import org.apache.xml.security.algorithms.MessageDigestAlgorithm
import org.apache.xml.security.signature.XMLSignature
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.CollaborationProtocolAgreement
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.EndpointTypeType
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.PartyInfo
import java.time.Instant
import java.util.Date

fun Route.whoAmI(): Route = get("/whoami") {
    log.info("whoAmI")
    val principal: TokenValidationContextPrincipal? = call.authentication.principal()
    if (principal != null && "dev-fss" == getEnvVar("NAIS_CLUSTER_NAME", "dev-fss")) {
        call.respond("Gyldig: " + principal.context.getJwtToken(AZURE_AD_AUTH)?.encodedToken)
    } else {
        call.respond(
            principal?.context?.anyValidClaims?.getStringClaim("NAVident") ?: "NULL"
        )
    }
}

fun Route.getCPA(cpaRepository: CPARepository): Route = get("/cpa/{$CPA_ID}") {
    val cpaId = call.parameters[CPA_ID] ?: throw BadRequestException("Mangler $CPA_ID")

    val cpa = cpaRepository.findCpa(cpaId) ?: throw NotFoundException("Fant ikke CPA $CPA_ID")
    call.respondText(
        contentType = ContentType.Text.Xml,
        text = cpa.asText()
    )
}

fun Route.getCpaView(cpaRepository: CPARepository): Route = get("/cpa/view") {
    val cpaId = call.request.queryParameters["id"]
    if (cpaId == null) {
        call.respondHtml { renderCpaView() }
        return@get
    }
    val cpa = cpaRepository.findCpa(cpaId)
    call.respondHtml { renderCpaView(cpa, notFound = if (cpa == null) cpaId else null) }
}

fun Route.deleteAllCPA(cpaRepository: CPARepository): Route = get("/cpa/deleteAll") {
    call.respond("Number of deleted cpa ${cpaRepository.deleteAll()}")
}

suspend fun findLatestValidCpaByHerid(herId: String, cpaRepository: CPARepository, sertifikatValidator: SertifikatValidator): CollaborationProtocolAgreement? {
    val now = Date()
    return cpaRepository.cpaByHerId(herId).entries
        .filter { (updateDate, cpa) -> cpa.start.before(now) && cpa.end.after(now) }
        .sortedByDescending { it.key }
        .firstOrNull { (updateDate, cpa) ->
            val partyInfo = cpa.getPartyInfoByTypeAndID(PartyTypeEnum.HER.type, herId)
            try {
                sertifikatValidator.validateCertificate(createX509Certificate(partyInfo.getCertificateForEncryption()))
                true
            } catch (ex: CertificateValidationException) {
                log.warn("Ugyldig sertifikat for CPA ${cpa.cpaid}", ex)
                false
            }
        }?.value
}

fun Route.getCPAWithHerId(
    cpaRepository: CPARepository,
    sertifikatValidator: SertifikatValidator
): Route =
    get("/cpa/her/{$HER_ID}") {
        val herId = call.parameters[HER_ID] ?: throw BadRequestException("Mangler $HER_ID")
        runCatching {
            findLatestValidCpaByHerid(herId, cpaRepository, sertifikatValidator)
                ?: throw NotFoundException("Fant ikke CPA for $HER_ID $herId")
        }.onSuccess {
            log.info("CPA ${it.cpaid} funnet for HER ID $herId")
            call.respond(HttpStatusCode.OK, it)
        }.onFailure {
            log.warn("Feil ved henting av CPA. ${it.localizedMessage}", it)
            call.respond(HttpStatusCode.NotFound, "Fant ikke CPA for $HER_ID $herId. ${it.localizedMessage}")
        }
    }

fun Route.partnerId(
    partnerRepository: PartnerRepository,
    cpaRepository: CPARepository,
    sertifikatValidator: SertifikatValidator
): Route =
    get("/partner/her/{$HER_ID}") {
        val herId = call.parameters[HER_ID] ?: throw BadRequestException("Mangler $HER_ID")
        val role = call.request.queryParameters[ROLE] ?: throw BadRequestException("Mangler $ROLE")
        val service = call.request.queryParameters[SERVICE] ?: throw BadRequestException("Mangler $SERVICE")
        val action = call.request.queryParameters[ACTION] ?: throw BadRequestException("Mangler $ACTION")
        val now = Date()

        runCatching {
            val sisteOppdatertCpa = cpaRepository.cpaByHerId(herId).onEach {
                log.info(xmlMarshaller.marshal(it.value))
            }.filter {
                it.value.start.before(now)
                it.value.end.after(now)
            }.filter {
                // filter out alle med revokert sertifikat
                val partyInfo = it.value.getPartyInfoByTypeAndID(PartyTypeEnum.HER.type, herId)
                runCatching {
                    sertifikatValidator.validateCertificate(createX509Certificate(partyInfo.getCertificateForEncryption()))
                }.isSuccess
            }.filter {
                // Sjekker at partner kan motta angitt melding
                val partyInfo = it.value.getPartyInfoByTypeAndID(PartyTypeEnum.HER.type, herId)
                runCatching {
                    partyInfoHasRoleServiceActionCombo(partyInfo, role, service, action, MessageDirection.RECEIVE)
                }.isSuccess
            }.maxBy {
                it.key
            }.value
            partnerRepository.findPartnerId(sisteOppdatertCpa.cpaid)
        }.onSuccess {
            log.info("Partner $it funnet for HER ID $herId")
            call.respond(HttpStatusCode.OK, it)
        }.onFailure {
            log.warn("Feil ved henting av $PARTNER_ID", it)
            when (it) {
                is MultiplePartnerException -> call.respond(
                    HttpStatusCode.Conflict,
                    "Fant multiple $PARTNER_ID for $HER_ID $herId. Dette er en ugyldig tilstand."
                )

                is PartnerNotFoundException -> call.respond(
                    HttpStatusCode.NotFound,
                    "Fant ikke $PARTNER_ID for $HER_ID $herId"
                )

                is CpaValidationException -> call.respond(
                    HttpStatusCode.BadRequest,
                    "Role, Service, Action kombinasjon ugyldig. [${it.message}]"
                )

                else -> call.respond(HttpStatusCode.NotFound, "Fant ikke $PARTNER_ID for $HER_ID $herId")
            }
        }
    }

fun Route.deleteCpa(cpaRepository: CPARepository): Route = delete("/cpa/delete/{$CPA_ID}") {
    val cpaId = call.parameters[CPA_ID] ?: throw BadRequestException("Mangler $CPA_ID")
    cpaRepository.deleteCpa(cpaId)
    "$cpaId slettet!".let {
        log.info(it)
        call.respond(it)
    }
}

fun Route.updatePreferredSource(cpaRepository: CPARepository): Route =
    post("/cpa/{$CPA_ID}/preferredSource/{$PREFERRED_SOURCE}") {
        val cpaId = call.parameters[CPA_ID] ?: throw BadRequestException("Mangler $CPA_ID")
        val preferredSource = call.parameters[PREFERRED_SOURCE]?.let {
            runCatching { PreferredSource.valueOf(it.uppercase()) }.getOrNull()
        } ?: throw BadRequestException("Mangler eller ugyldig $PREFERRED_SOURCE, må være en av ${PreferredSource.entries}")
        if (cpaRepository.updatePreferredSource(cpaId, preferredSource)) {
            log.info("Satt preferred_source=$preferredSource for CPA $cpaId")
            call.respond(HttpStatusCode.OK, "Satt preferred_source=$preferredSource for CPA $cpaId")
        } else {
            throw NotFoundException("Fant ikke CPA $cpaId")
        }
    }

fun Route.getCpasWithPreferredSourceAdresseregisteret(cpaRepository: CPARepository): Route =
    get("/cpa/preferredSource/adresseregisteret") {
        val cpaIds = cpaRepository.findCpaIdsByPreferredSource(PreferredSource.ADRESSEREGISTERET)
        log.info("Fant ${cpaIds.size} CPA(er) med preferredSource=${PreferredSource.ADRESSEREGISTERET}")
        call.respond(HttpStatusCode.OK, cpaIds)
    }

fun Route.getTimeStampsDeprecated(): Route = get("/cpa/timestamps") {
    log.warn("Timestamps last_updated (deprecated endpoint)")
    call.respondRedirect("/cpa/timestamps/last_updated", permanent = true)
}

fun Route.getTimeStamps(cpaRepository: CPARepository): Route = get("/cpa/timestamps/last_updated") {
    log.info("Timestamps last_updated")
    call.respond(
        HttpStatusCode.OK,
        cpaRepository.findTimestampsCpaUpdated(
            withContext(Dispatchers.IO) {
                return@withContext call.request.headers[CPA_IDS]
                    .let {
                        if (!it.isNullOrBlank()) {
                            it.split(",")
                        } else {
                            emptyList()
                        }
                    }
            }
        )
    )
}

fun Route.getTimeStampsLatestDeprecated() = get("/cpa/timestamps/latest") {
    log.warn("Timestamps latest last_updated (deprecated endpoint)")
    call.respondRedirect("/cpa/timestamps/last_updated/latest", permanent = true)
}

fun Route.getTimeStampsLatest(cpaRepository: CPARepository) = get("/cpa/timestamps/last_updated/latest") {
    log.info("Timestamps latest last_updated")
    val latestTimestamp = withContext(Dispatchers.IO) {
        cpaRepository.findTimestampCpaLatestUpdated()
    }
    when (latestTimestamp) {
        null -> call.respond(HttpStatusCode.NotFound, "No timestamps found")
        else -> call.respond(HttpStatusCode.OK, latestTimestamp)
    }
}

fun Route.getTimeStampsLastUsed(cpaRepository: CPARepository): Route = get("/cpa/timestamps/last_used") {
    log.info("Timestamps last_used")
    call.respond(
        HttpStatusCode.OK,
        cpaRepository.findTimestampsCpaLastUsed()
    )
}

fun Route.postCpa(cpaRepository: CPARepository) = post("/cpa") {
    log.info("post-cpa")
    val cpaString = call.receive<String>()
    // TODO en eller annen form for validering av CPA
    val updatedDateString: String? = call.request.headers["updated_date"]
    val cpa = xmlMarshaller.unmarshal(cpaString, CollaborationProtocolAgreement::class.java)

    cpaRepository
        .updateOrInsert(CPARepository.CpaDbEntry(cpa, updatedDateString))
        .also {
            log.info("Updated or Inserted CPA $it in repo")
            call.respond(HttpStatusCode.OK, "Updated or Inserted CPA $it in repo")
        }
}

fun ValidationRequest.validateServiceAction(validRoles: ValidRoles) {
    if (isSignalMessage()) return
    if (!validRoles.isValidServiceAction(direction, addressing.service, addressing.action)) {
        throw CpaValidationException(
            "Ugyldig kombinasjon av service ${addressing.service}, action ${addressing.action}",
            recoverable = false
        )
    }
}

fun ValidationRequest.resolveOutgoingAddressing(validRoles: ValidRoles): Addressing {
    if (addressing.service == EBMS_SERVICE_URI) return addressing
    val mapping = validRoles.findOutgoing(addressing.service, addressing.action)
        ?: throw NotFoundException("Fant ikke rollekonfigurasjon for utgående melding med service ${addressing.service} og action ${addressing.action}")
    return addressing.copy(
        from = addressing.from.copy(role = mapping.fromRole),
        to = addressing.to.copy(role = mapping.toRole)
    )
}

@Throws(CpaValidationException::class)
fun ValidationRequest.validateIncomingRoles(validRoles: ValidRoles) {
    if (addressing.service == EBMS_SERVICE_URI) return
    if (!validRoles.isValidIncoming(addressing.from.role, addressing.to.role, addressing.service, addressing.action)) {
        throw CpaValidationException(
            "Ugyldig kombinasjon for innkommende melding: fromRole ${addressing.from.role}, toRole ${addressing.to.role}, " +
                "service ${addressing.service}, action ${addressing.action}"
        )
    }
}

suspend fun AdresseregisterValidator.validateWithAR(
    cpaRepository: CPARepository,
    originalRequest: ValidationRequest,
    sertifikatValidator: SertifikatValidator,
    validRoles: ValidRoles = no.nav.emottak.cpa.configuration.validRoles
): ValidationResult {
    originalRequest.validateServiceAction(validRoles)
    if (!cpapiActive) {
        throw NotFoundException("Fant ikke CPA og adreseregisterValidator er deaktivert.")
    }
    val validateRequest = when (originalRequest.direction) {
        Direction.OUT -> originalRequest.copy(addressing = originalRequest.resolveOutgoingAddressing(validRoles))
        Direction.IN -> originalRequest.also { it.validateIncomingRoles(validRoles) }
    }
    val fromHerId = validateRequest.addressing.from.partyId.firstOrNull { it.type == "HER" }?.value
        ?: throw NotFoundException("Melding mangler From party av type HER")
    val toHerId = validateRequest.addressing.to.partyId.firstOrNull { it.type == "HER" }?.value
        ?: throw NotFoundException("Melding mangler To party av type HER")
    log.warn("Cpa finnes ikke for Partner $fromHerId. Forsøker å hente informasjon fra adresseregisteret.")
    try {
        val validSignatureDetails = SignatureDetails(
            certificate = decodeBase64(
                (getSigningCertificate(fromHerId).certificateValue ?: throw NotFoundException("Fant ikke signeringssertifikat for $fromHerId")).toByteArray()
            ),
            signatureAlgorithm = XMLSignature.ALGO_ID_SIGNATURE_RSA_SHA256,
            hashFunction = MessageDigestAlgorithm.ALGO_ID_DIGEST_SHA256
        )
        sertifikatValidator.validateCertificate(createX509Certificate(validSignatureDetails.certificate))
        val allPurposeEdiEndpoint =
            EmailAddress(getEdiAddress(toHerId) ?: "", EndpointTypeType.ALL_PURPOSE)
        return ValidationResult(
            EbmsProcessing(),
            PayloadProcessing(
                validSignatureDetails,
                decodeBase64(
                    (getEncryptionCertificate(toHerId).certificateValue ?: throw NotFoundException("Fant ikke krypteringssertifikat for $toHerId")).toByteArray()
                ),
                cpaRepository.getProcessConfig(
                    validateRequest.addressing.from.role,
                    validateRequest.addressing.service,
                    validateRequest.addressing.action
                )
            ),
            listOf(allPurposeEdiEndpoint),
            listOf(allPurposeEdiEndpoint),
            cpaAddressing = validateRequest.addressing.takeIf { validateRequest.direction == Direction.OUT },
            latestCpa = validateRequest.cpaId
        )
    } catch (ex: Exception) {
        log.error("Error fetching data from AR ", ex)
        throw ex
    }
}

fun ValidationRequest.getToFromPartyInfo(cpa: CollaborationProtocolAgreement): Triple<PartyInfo, PartyInfo, Addressing?> {
    val toParty: PartyInfo
    val fromParty: PartyInfo
    var cpaAddressing: Addressing? = null
    if (direction == Direction.OUT) { // Uten CPA (adresseregisteret) hentes roller fra roles/valid-roles.yaml
        fromParty =
            cpa.getValidPartyInfosSender(addressing.service, addressing.action)
                .firstOrNull()
                .also { log.info("Found FromParty in CPA. Name: ${it?.partyName}, IDs: ${it?.partyId?.actuallyUsefulToString()}") }
                ?: throw NotFoundException("Fant ikke avsender for CPA $cpaId")
        toParty = cpa.getValidPartyInfosReceiver(addressing.service, addressing.action)
            .firstOrNull()
            .also { log.info("Found ToParty in CPA. Name: ${it?.partyName}, IDs: [${it?.partyId?.actuallyUsefulToString()}]") }
            ?: throw NotFoundException("Fant ikke mottaker for CPA $cpaId")
        cpaAddressing = Addressing(
            toParty.toDomainModelReceiver(addressing.service, addressing.action),
            fromParty.toDomainModelSender(addressing.service, addressing.action),
            addressing.service,
            addressing.action
        )
    } else {
        fromParty = cpa.getPartyInfoByTypeAndID(addressing.from.partyId) // Delivery Failure
        toParty = cpa.getPartyInfoByTypeAndID(addressing.to.partyId) // Delivery Failure
    }
    return Triple(toParty, fromParty, cpaAddressing)
}

private suspend fun findFallbackCpaForValidationRequest(
    validateRequest: ValidationRequest,
    cpaRepository: CPARepository,
    sertifikatValidator: SertifikatValidator
): CollaborationProtocolAgreement? {
    if (validateRequest.direction != Direction.OUT) {
        return null
    }

    val receiverHerId = validateRequest.addressing.to.partyId
        .firstOrNull { it.type == "HER" }
        ?.value
        ?: return null

    return findLatestValidCpaByHerid(
        receiverHerId,
        cpaRepository,
        sertifikatValidator
    )
}

fun Route.validateCpa(
    cpaRepository: CPARepository,
    partnerRepository: PartnerRepository,
    eventRegistrationService: EventRegistrationService,
    sertifikatValidator: SertifikatValidator,
    adresseregisterValidator: AdresseregisterValidator?
) = post("/cpa/validate/{$REQUEST_ID}") {
    var validateRequest = call.receive(ValidationRequest::class)
    val requestId = call.parameters[REQUEST_ID] ?: throw BadRequestException("Mangler $REQUEST_ID")
    try {
        log.info(validateRequest.marker(), "Validerer ebms mot CPA")
        validateRequest.validateServiceAction(validRoles)
        val cpaById = cpaRepository.findCpaWithPreferredSource(validateRequest.cpaId)
        val (existingCpa, lastUsed, preferredSource) = cpaById
            ?: CPARepository.CpaAndPreferredSource(
                findFallbackCpaForValidationRequest(validateRequest, cpaRepository, sertifikatValidator),
                Instant.now(),
                PreferredSource.CPA
            )
        val preferAdresseregisteret = preferredSource == PreferredSource.ADRESSEREGISTERET ||
            (validateRequest.direction == Direction.IN && validateRequest.isSignalMessage())
        if (existingCpa == null || preferAdresseregisteret) {
            if (preferAdresseregisteret && // TODO, fjern denne når alle uten CPA skal valideres mot AR.
                adresseregisterValidator != null && adresseregisterValidator.cpapiActive
            ) {
                log.info(validateRequest.marker(), "Using Adresseregisteret instead of CPA lookup for ${validateRequest.cpaId}.")
                runCatching {
                    adresseregisterValidator.validateWithAR(cpaRepository, validateRequest, sertifikatValidator)
                }.onSuccess { arValidationResult ->
                    if (arValidationResult.valid()) {
                        if (validateRequest.isSignalMessage()) {
                            log.info(validateRequest.marker(), "Signalmelding validert OK mot AR.")
                        }
                        call.respond(arValidationResult)
                        return@post
                    } else {
                        log.error(validateRequest.marker(), arValidationResult.error?.joinToString(",") { it.descriptionText })
                    }
                }.onFailure {
                    log.error(validateRequest.marker(), "Error validering CPA ${validateRequest.cpaId} mot adresseregisteret. ${it.localizedMessage}", it)
                }
            }
            if (existingCpa == null) {
                log.error(validateRequest.marker(), "Fant ikke CPA med ID: ${validateRequest.cpaId}.")
                eventRegistrationService.registerEvent(
                    EventType.VALIDATION_AGAINST_CPA_FAILED,
                    validateRequest,
                    requestId,
                    Json.encodeToString(
                        mapOf(EventDataType.ERROR_MESSAGE.value to "Fant ikke CPA med ID: ${validateRequest.cpaId}")
                    )
                )
                call.respond(
                    HttpStatusCode.OK,
                    ValidationResult(
                        error = listOf(
                            Feil(ErrorCode.DELIVERY_FAILURE, "Fant ikke CPA med ID: ${validateRequest.cpaId}")
                        )
                    )
                )
                return@post
            }
        }
        val cpa = if (adresseregisterValidator != null) {
            adresseregisterValidator.renewCpa(existingCpa, validateRequest, sertifikatValidator)
        } else {
            existingCpa
        }
        updateLastUsed(cpaRepository, lastUsed, validateRequest)
        val (toParty, fromParty, cpaAddressing) = validateRequest.getToFromPartyInfo(cpa) // TODO: Må kunne håndteres CPA-løst
        if (cpaAddressing != null) {
            validateRequest = validateRequest.copy(
                addressing = cpaAddressing
            )
        }

        if (!validateRequest.isSignalMessage()) {
            cpa.validate(if (cpaById == null) validateRequest.copy(cpaId = cpa.cpaid) else validateRequest)
        } // Delivery Failure
        val encryptionCertificate = toParty.getCertificateForEncryption()
        val signingCertificate = fromParty.getCertificateForSignatureValidation(
            validateRequest.addressing.from.role,
            validateRequest.addressing.service,
            validateRequest.addressing.action
        ) // Security Failure

        runCatching {
            sertifikatValidator.validateCertificate(
                createX509Certificate(signingCertificate.certificate).also {
                    log.debug(validateRequest.marker(), "signingCertificate: {}", it)
                }
            )
        }.onFailure {
            log.error(validateRequest.marker(), "Validation feilet i sertifikat sjekk", it)
            throw it
        }
        val result = ValidationResult(
            EbmsProcessing(),
            PayloadProcessing(
                signingCertificate,
                encryptionCertificate,
                cpaRepository.getProcessConfig(
                    validateRequest.addressing.from.role,
                    validateRequest.addressing.service,
                    validateRequest.addressing.action
                )
            ),
            toParty.getSignalEmailAddress(validateRequest),
            toParty.getReceiveEmailAddress(validateRequest),
            this.runCatching { partnerRepository.findPartnerId(cpa.cpaid) }.getOrNull(),
            cpaAddressing = validateRequest.addressing,
            receiverHttpEndpoint = toParty.getReceiveHttpEndpoint(validateRequest),
            latestCpa = cpa.cpaid
        )
        if (cpa !== existingCpa) {
            cpaRepository.updateOrInsert(CPARepository.CpaDbEntry(cpa, null))
            log.info(validateRequest.marker(), "Renewed CPA ${cpa.cpaid} using certificates from Adresseregisteret")
        }
        call.respond(HttpStatusCode.OK, result)

        eventRegistrationService.registerEvent(
            EventType.MESSAGE_VALIDATED_AGAINST_CPA,
            validateRequest,
            requestId,
            Json.encodeToString(
                mapOf(EventDataType.SENDER_NAME.value to fromParty.partyName)
            )
        )
    } catch (ebmsEx: EbmsException) {
        eventRegistrationService.registerEvent(
            EventType.VALIDATION_AGAINST_CPA_FAILED,
            validateRequest,
            requestId,
            ebmsEx.toEventDataJson()
        )
        log.error(validateRequest.marker(), ebmsEx.message, ebmsEx)
        call.respond(
            HttpStatusCode.OK,
            ValidationResult(error = ebmsEx.feil)
        )
    } catch (ex: NotFoundException) {
        eventRegistrationService.registerEvent(
            EventType.VALIDATION_AGAINST_CPA_FAILED,
            validateRequest,
            requestId,
            ex.toEventDataJson()
        )
        log.error(validateRequest.marker(), "${ex.message}")
        call.respond(
            HttpStatusCode.OK,
            ValidationResult(error = listOf(Feil(ErrorCode.DELIVERY_FAILURE, "${ex.message}")))
        )
    } catch (ex: Exception) {
        eventRegistrationService.registerEvent(
            EventType.VALIDATION_AGAINST_CPA_FAILED,
            validateRequest,
            requestId,
            ex.toEventDataJson()
        )

        log.error(validateRequest.marker(), ex.message, ex)
        call.respond(
            HttpStatusCode.OK,
            ValidationResult(error = listOf(Feil(ErrorCode.UNKNOWN, "Unexpected error during cpa validation")))
        )
    }
}

private fun ValidationRequest.isSignalMessage(): Boolean = this.addressing.service == EBMS_SERVICE_URI &&
    (this.addressing.action == MESSAGE_ERROR_ACTION || this.addressing.action == ACKNOWLEDGMENT_ACTION)

private fun updateLastUsed(cpaRepository: CPARepository, lastUsed: Instant?, validateRequest: ValidationRequest) {
    if (lastUsed.isMoreThanXMinutesAgo(x = 5)) {
        if (!cpaRepository.updateCpaLastUsed(validateRequest.cpaId)) {
            log.warn(
                validateRequest.marker(),
                "Feilet med å oppdatere last_used for CPA '${validateRequest.cpaId}'"
            )
        } else {
            log.debug(
                validateRequest.marker(),
                "Oppdaterte last_used for CPA '${validateRequest.cpaId}'"
            )
        }
    }
}

fun Route.getEncryptionCertificate(cpaRepository: CPARepository) =
    get("/cpa/{$CPA_ID}/party/{$PARTY_TYPE}/{$PARTY_ID}/encryption/certificate") {
        val cpaId = call.parameters[CPA_ID] ?: throw BadRequestException("Mangler $CPA_ID")
        val partyType = call.parameters[PARTY_TYPE] ?: throw BadRequestException("Mangler $PARTY_TYPE")
        val partyId = call.parameters[PARTY_ID] ?: throw BadRequestException("Mangler $PARTY_ID")
        val cpa = cpaRepository.findCpa(cpaId) ?: throw NotFoundException("Ingen CPA med ID $cpaId funnet")
        val partyInfo = cpa.getPartyInfoByTypeAndID(partyType, partyId)
        call.respond(partyInfo.getCertificateForEncryption())
    }

fun Route.getSigningCertificate(
    cpaRepository: CPARepository,
    sertifikatValidator: SertifikatValidator,
    adresseregisterValidator: AdresseregisterValidator?
) = post("/signing/certificate") {
    val signatureDetailsRequest = call.receive(SignatureDetailsRequest::class)
    val cpa = cpaRepository.findCpa(signatureDetailsRequest.cpaId)

    if (cpa == null) {
        if (adresseregisterValidator == null || !adresseregisterValidator.cpapiActive) {
            throw NotFoundException("Ingen CPA med ID ${signatureDetailsRequest.cpaId} funnet")
        }
        val herid = signatureDetailsRequest.partyId
        try {
            val signingCertificate = decodeBase64(
                (adresseregisterValidator.getSigningCertificate(herid).certificateValue ?: throw NotFoundException("Fant ikke signeringssertifikat for $herid")).toByteArray()
            )
            runCatching {
                sertifikatValidator.validateCertificate(createX509Certificate(signingCertificate))
            }.onFailure {
                log.warn(signatureDetailsRequest.marker(), "Signatursjekk feilet", it)
            }
            call.respond(
                SignatureDetails(
                    certificate = signingCertificate,
                    signatureAlgorithm = XMLSignature.ALGO_ID_SIGNATURE_RSA_SHA256,
                    hashFunction = MessageDigestAlgorithm.ALGO_ID_DIGEST_SHA256
                )
            )
        } catch (ex: Exception) {
            log.error("Error while fetching arSignCertificate <$herid>", ex)
            call.respondText(ex.localizedMessage, ContentType.Text.Plain, HttpStatusCode.InternalServerError)
        }
        return@post
    }
    try {
        val partyInfo =
            cpa.getPartyInfoByTypeAndID(signatureDetailsRequest.partyType, signatureDetailsRequest.partyId)
        val signatureDetails = partyInfo.getCertificateForSignatureValidation(
            signatureDetailsRequest.role,
            signatureDetailsRequest.service,
            signatureDetailsRequest.action
        )
        // TODO Strengere signatursjekk. Nå er den snill og resultatet logges bare
        runCatching {
            sertifikatValidator.validateCertificate(createX509Certificate(signatureDetails.certificate))
        }.onFailure {
            log.warn(signatureDetailsRequest.marker(), "Signatursjekk feilet", it)
        }
        call.respond(signatureDetails)
    } catch (ex: CpaValidationException) {
        log.warn(signatureDetailsRequest.marker(), ex.message, ex)
        call.respond(HttpStatusCode.BadRequest, ex.localizedMessage)
    }
}

fun Route.getMessagingCharacteristics(cpaRepository: CPARepository) =
    post("/cpa/messagingCharacteristics") {
        val request = call.receive(MessagingCharacteristicsRequest::class)

        val cpa = cpaRepository.findCpa(request.cpaId) ?: throw NotFoundException("CPA not found for ID ${request.cpaId}")
        val fromParty = cpa.getValidPartyInfosSender(request.service, request.action).firstOrNull()
            ?: throw BadRequestException("Fant ikke gyldig fromParty for service ${request.service} og action ${request.action}")
        val deliveryChannel = runCatching {
            fromParty.getSendDeliveryChannel(request.role, request.service, request.action)
        }.onFailure {
            throw BadRequestException("Fant ingen gyldig delivery channel for role ${request.role}, service ${request.service} og action ${request.action}")
        }.getOrThrow()

        val response = MessagingCharacteristicsResponse(
            requestId = request.requestId,
            ackRequested = deliveryChannel.messagingCharacteristics.ackRequested,
            ackSignatureRequested = deliveryChannel.messagingCharacteristics.ackSignatureRequested,
            duplicateElimination = deliveryChannel.messagingCharacteristics.duplicateElimination
        )

        call.respond(response)
    }

fun Route.getAdresseregisterData(adresseregisterValidator: AdresseregisterValidator) =
    get("/cpa/adresseregister/her/{$HER_ID}") {
        val herId = call.parameters[HER_ID] ?: throw BadRequestException("Mangler $HER_ID")
        try {
            call.respond(
                status = HttpStatusCode.OK,
                message = adresseregisterValidator.getCommunicationParty(herId)
            )
        } catch (ex: Exception) {
            log.error("Error while fetching communication party <$herId>", ex)
            call.respondText(ex.localizedMessage, ContentType.Text.Plain, HttpStatusCode.InternalServerError)
        }
    }

fun Route.getARSignCertificate(adresseregisterValidator: AdresseregisterValidator) =
    get("/cpa/adresseregister/her/{$HER_ID}/signing") {
        val herId = call.parameters[HER_ID] ?: throw BadRequestException("Mangler $HER_ID")
        try {
            call.respond(
                status = HttpStatusCode.OK,
                message = adresseregisterValidator.getSigningCertificate(herId)
            )
        } catch (ex: Exception) {
            log.error("Error while fetching signing certificate <$herId>", ex)
            call.respondText(ex.localizedMessage, ContentType.Text.Plain, HttpStatusCode.InternalServerError)
        }
    }

fun Route.getAREncryptCertificate(adresseregisterValidator: AdresseregisterValidator) =
    get("/cpa/adresseregister/her/{$HER_ID}/encryption") {
        val herId = call.parameters[HER_ID] ?: throw BadRequestException("Mangler $HER_ID")
        try {
            call.respond(
                status = HttpStatusCode.OK,
                message = adresseregisterValidator.getEncryptionCertificate(herId)
            )
        } catch (ex: Exception) {
            log.error("Error while fetching encryption certificate <$herId>", ex)
            call.respondText(ex.localizedMessage, ContentType.Text.Plain, HttpStatusCode.InternalServerError)
        }
    }

fun Routing.registerHealthEndpoints(
    collectorRegistry: PrometheusMeterRegistry,
    cpaRepository: CPARepository
) {
    get("/internal/health/liveness") {
        call.respondText("Liveness OK")
    }
    get("/internal/health/readiness") {
        runCatching {
            cpaRepository.findTimestampCpaLatestUpdated()
        }.onSuccess {
            call.respond(HttpStatusCode.OK, "Readiness OK")
        }.onFailure {
            log.warn("Readiness not OK! Reason: ${it.localizedMessage}", it)
            call.respond(HttpStatusCode.InternalServerError, "Readiness not OK! Reason: ${it.localizedMessage}")
        }
    }
    get("/prometheus") {
        call.respond(collectorRegistry.scrape())
    }
}

fun Route.partnerID(cpaRepository: CPARepository) = get("/cpa/partnerId/{$HER_ID}") {
}

private const val CPA_ID = "cpaId"
private const val PREFERRED_SOURCE = "preferredSource"
private const val CPA_IDS = "cpaIds"
private const val PARTY_TYPE = "partyType"
private const val PARTY_ID = "partyId"
private const val REQUEST_ID = "requestId"
private const val HER_ID = "herId"
private const val PARTNER_ID = "partnerId"
private const val ROLE = "role"
private const val SERVICE = "service"
private const val ACTION = "action"
