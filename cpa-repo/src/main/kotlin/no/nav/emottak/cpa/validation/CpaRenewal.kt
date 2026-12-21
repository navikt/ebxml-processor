package no.nav.emottak.cpa.validation

import no.nav.emottak.cpa.asText
import no.nav.emottak.cpa.feil.SecurityException
import no.nav.emottak.cpa.getCertificateForEncryption
import no.nav.emottak.cpa.getCertificateForSignatureValidation
import no.nav.emottak.cpa.getPartyInfoByTypeAndID
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.ValidationRequest
import no.nav.emottak.message.xml.xmlMarshaller
import no.nav.emottak.util.createX509Certificate
import no.nav.emottak.util.decodeBase64
import no.nav.emottak.validering.sertifikat.SertifikatValidator
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.Certificate
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.CollaborationProtocolAgreement
import org.w3._2000._09.xmldsig_.KeyInfoType
import org.w3._2000._09.xmldsig_.ObjectFactory
import org.w3._2000._09.xmldsig_.X509DataType
import java.util.Date

suspend fun AdresseregisterValidator.renewCpa(
    cpa: CollaborationProtocolAgreement,
    request: ValidationRequest,
    validator: SertifikatValidator,
    now: Date = Date()
): CollaborationProtocolAgreement {
    val envelopeCertificate = request.verifiedEnvelopeCertificate ?: return cpa
    if (!cpapiActive || request.direction != Direction.IN) return cpa
    cpa.validateCpaId(request.cpaId)
    cpa.hasRoleServiceActionCombo(request.addressing)
    if (cpa.start.after(now)) {
        cpa.validateCpaDatoGyldig()
    }

    val sender = cpa.getPartyInfoByTypeAndID(request.addressing.from.partyId)
    val herId = request.addressing.from.partyId.singleOrNull { it.type == "HER" }?.value
        ?: throw SecurityException("CPA-fornyelse krever én HER-ID for avsender")
    if (cpa.getPartyInfoByTypeAndID("HER", herId) !== sender ||
        sender === cpa.getPartyInfoByTypeAndID(request.addressing.to.partyId)
    ) {
        throw SecurityException("HER-ID for CPA-fornyelse tilhører ikke avsender")
    }
    val oldSigning = sender.getCertificateForSignatureValidation(
        request.addressing.from.role,
        request.addressing.service,
        request.addressing.action
    ).certificate
    val oldEncryption = createX509Certificate(sender.getCertificateForEncryption())
    if (cpa.end.after(now) && oldSigning.contentEquals(envelopeCertificate) &&
        !oldEncryption.notAfter.before(now) && !oldEncryption.notBefore.after(now)
    ) {
        return cpa
    }

    val signing = decodeBase64(
        (getSigningCertificate(herId).certificateValue ?: throw SecurityException("Mangler signeringssertifikat i AR")).toByteArray()
    )
    if (!signing.contentEquals(envelopeCertificate)) {
        throw SecurityException("Konvoluttsertifikatet matcher ikke signeringssertifikatet i AR")
    }
    val encryption = decodeBase64(
        (getEncryptionCertificate(herId).certificateValue ?: throw SecurityException("Mangler krypteringssertifikat i AR")).toByteArray()
    )
    val signingX509 = createX509Certificate(signing)
    val encryptionX509 = createX509Certificate(encryption)
    validator.validateCertificate(signingX509)
    validator.validateCertificate(encryptionX509)

    val renewed = xmlMarshaller.unmarshal(cpa.asText(), CollaborationProtocolAgreement::class.java)
    val renewedSender = renewed.getPartyInfoByTypeAndID("HER", herId)
    val signingRefs = renewedSender.docExchange.mapNotNull {
        it.ebXMLSenderBinding?.senderNonRepudiation?.signingCertificateRef
    }
    val encryptionRefs = renewedSender.collaborationRole.flatMap { it.applicationCertificateRef }
    val signingId = (signingRefs.first().certId as Certificate).certId
    val encryptionId = (encryptionRefs.first().certId as Certificate).certId
        .let { if (it == signingId) "${it}_AR_encryption" else it }
    val newSigning = certificate(signingId, signing)
    val newEncryption = certificate(encryptionId, encryption)
    renewedSender.certificate.removeAll { it.certId == signingId || it.certId == encryptionId }
    renewedSender.certificate.addAll(listOf(newSigning, newEncryption))
    signingRefs.forEach { it.certId = newSigning }
    encryptionRefs.forEach { it.certId = newEncryption }
    renewed.end = minOf(signingX509.notAfter, encryptionX509.notAfter)
    renewed.validate(request)
    return renewed
}

private fun certificate(id: String, bytes: ByteArray): Certificate {
    val factory = ObjectFactory()
    return Certificate().apply {
        certId = id
        keyInfo = KeyInfoType().apply {
            content.add(
                factory.createX509Data(
                    X509DataType().apply {
                        x509IssuerSerialOrX509SKIOrX509SubjectName.add(factory.createX509DataTypeX509Certificate(bytes))
                    }
                )
            )
        }
    }
}
