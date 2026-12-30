package no.nav.emottak.ebms.validation

import no.nav.emottak.message.exception.CertificateValidationException
import no.nav.emottak.message.exception.SignatureValidationException
import no.nav.emottak.message.model.EbmsAttachment
import no.nav.emottak.message.model.SignatureDetails
import no.nav.emottak.util.retrievePublicX509Certificate
import no.nav.emottak.util.retrieveSignatureElement
import org.apache.xml.security.algorithms.MessageDigestAlgorithm
import org.apache.xml.security.algorithms.SignatureAlgorithm
import org.apache.xml.security.keys.KeyInfo
import org.apache.xml.security.signature.MissingResourceFailureException
import org.apache.xml.security.signature.SignedInfo
import org.apache.xml.security.signature.XMLSignature
import org.apache.xml.security.transforms.Transforms
import org.apache.xml.security.utils.Constants
import org.w3c.dom.Document
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.Date

/**
 * https://git.sarepta.ehelse.no/publisert/standarder/raw/master/kravdokument/ValideringAvebXMLMeldinger/HITS%201172_2017%20Validering%20av%20ebXML-meldinger%20-oppdatert.pdf
 * 5.10.1 Validering av signatur
 *
 * Dekket: 45, 52, 363, 42 , 32, 39, 40, 34, 33, 37, 36, 35, 38, 41, 64, 85, 103, 65, 46, 84, 50
 * Mangler: 104 (sertifikatsjekk), 105 (sertifikatsjekk) //TODO
 *
 */
class SignaturValidator {

    companion object {
        init {
            System.setProperty("org.apache.xml.security.ignoreLineBreaks", "true")
            org.apache.xml.security.Init.init()
        }

        fun validate(
            signatureDetails: SignatureDetails,
            dokument: Document,
            attachments: List<EbmsAttachment>,
            clock: Clock = Clock.systemUTC()
        ) {
            validateSignature(signatureDetails, dokument, attachments, clock)
        }

        fun validateEnvelope(
            dokument: Document,
            attachments: List<EbmsAttachment>,
            clock: Clock = Clock.systemUTC()
        ): ByteArray = validateSignature(null, dokument, attachments, clock).encoded

        private fun validateSignature(
            signatureDetails: SignatureDetails?,
            dokument: Document,
            attachments: List<EbmsAttachment>,
            clock: Clock
        ): X509Certificate {
            // TODO Sjekk isNonRepudiation?
            val xmlSignature = dokument.retrieveSignatureElement()
            xmlSignature.validateIn()
            val sertifikatFraSignatur = xmlSignature.retrievePublicX509Certificate()
            if (Date.from(clock.instant()).after(sertifikatFraSignatur.notAfter)) {
                throw CertificateValidationException(
                    "Sertifikat utløpt <${sertifikatFraSignatur.notAfter}>",
                    recoverable = false,
                    x509Certificate = sertifikatFraSignatur
                )
            }
            val sertfikatFraCPA = signatureDetails?.retrievePublicX509Certificate()
            if (sertfikatFraCPA != null && sertifikatFraSignatur != sertfikatFraCPA) {
                throw SignatureValidationException(
                    "Signert med annet sertifikat enn definert i CPA. " +
                        "Signatur: <${sertifikatFraSignatur.serialNumber.toString(16)}>, " +
                        "CPA: <${sertfikatFraCPA.serialNumber.toString(16)}>"
                )
            }
            try {
                if (!verify(
                        sertifikatFraSignatur,
                        xmlSignature,
                        attachments
                    )
                ) {
                    throw SignatureValidationException("Signaturvalidering feilet")
                }
            } catch (e: MissingResourceFailureException) {
                throw SignatureValidationException("Signaturvalidering feilet", e)
            }
            return sertifikatFraSignatur
        }

        private fun verify(
            certificate: X509Certificate,
            signature: XMLSignature,
            attachments: List<EbmsAttachment>
        ): Boolean {
            val resolver = EbMSAttachmentResolver(attachments)
            signature.addResourceResolver(resolver)
            return signature.checkSignatureValue(certificate)
        }
    }
}

private fun XMLSignature.validateIn() {
    val keyInfo = this.keyInfo ?: throw SignatureValidationException("KeyInfo mangler fra signatur", recoverable = false)
    keyInfo.validateIn()
    this.signedInfo.validateIn()
}

private fun KeyInfo.validateIn() {
    if (this.lengthX509Data() != 1) throw SignatureValidationException("X509Data mangler fra signatur", recoverable = false)
    if (this.itemX509Data(0).lengthCertificate() != 1 || this.x509Certificate == null) throw SignatureValidationException("X509Certificate mangler fra X509Data", recoverable = false)
}

private fun SignedInfo.validateIn() {
    this.signatureAlgorithm.isValidSignatureMethodAlgorithm()
    this.validateReferences()
}

private fun SignedInfo.validateReferences() {
    var foundRootReference = false
    val referenceLength = this.length(Constants.SignatureSpecNS, Constants._TAG_REFERENCE)
    if (referenceLength < 1) throw SignatureValidationException("Mangler signature reference")
    for (i in 0 until referenceLength) {
        val reference = this.item(i)
        val uri = reference.uri ?: throw SignatureValidationException("URI mangler for reference")
        if (reference.digestValue == null || reference.digestValue.isEmpty()) throw SignatureValidationException("Digest value mangler i reference")
        reference.messageDigestAlgorithm.isValidDigestMethodAlgorithm()
        if (uri == "") {
            foundRootReference = true
            // if (reference.transforms.length != 3) throw SignatureException("Root reference skal ha 3 references, har ${reference.transforms.length}")
            // NB: for å være oasis compliant skal disse være i rekkefølge... men vi er pragmatiske
            with(mutableListOf<String>()) {
                for (transformIndex in 0 until reference.transforms.length) {
                    this.add(reference.transforms.item(transformIndex).uri)
                }
                if (!this.contains(Transforms.TRANSFORM_ENVELOPED_SIGNATURE)) throw SignatureValidationException("Transform: ${Transforms.TRANSFORM_ENVELOPED_SIGNATURE} mangler! $this")
                if (!this.contains(Transforms.TRANSFORM_XPATH)) log.warn("Transform: ${Transforms.TRANSFORM_XPATH} mangler! $this") // throw SignatureException(("Transform 2 har feil uri! ${reference.transforms.item(1).uri}"))
                if (!this.contains(Transforms.TRANSFORM_C14N_OMIT_COMMENTS) &&
                    !this.contains(Transforms.TRANSFORM_C14N_EXCL_OMIT_COMMENTS)
                ) {
                    throw SignatureValidationException(("Transform: ${Transforms.TRANSFORM_C14N_OMIT_COMMENTS} og ${Transforms.TRANSFORM_C14N_EXCL_OMIT_COMMENTS} mangler! $this"))
                }
            }
        } else if (!uri.startsWith(CID_PREFIX)) throw SignatureValidationException("Ugyldig URI $uri! Kun reference uri som starter med $CID_PREFIX er tillatt")
    }
    if (!foundRootReference) throw SignatureValidationException("Root reference mangler!")
}

private fun SignatureAlgorithm.isValidSignatureMethodAlgorithm() {
    if (!validSignatureAlgorithms.contains(this.algorithmURI)) {
        throw SignatureValidationException("Ugyldig signaturalgoritme. ($algorithmURI) ikke en av $validSignatureAlgorithms")
    }
}
private fun MessageDigestAlgorithm.isValidDigestMethodAlgorithm() {
    if (!validMessageDigestAlgorithms.contains(this.algorithmURI)) {
        throw SignatureValidationException("Ugyldig digest method algoritme. ($algorithmURI) ikke en av $validMessageDigestAlgorithms\")")
    }
}

private val validMessageDigestAlgorithms = listOf(
    MessageDigestAlgorithm.ALGO_ID_DIGEST_SHA256,
    MessageDigestAlgorithm.ALGO_ID_DIGEST_SHA1 // TODO Burde vi fjerne sha1?
)
private val validSignatureAlgorithms = listOf(
    XMLSignature.ALGO_ID_SIGNATURE_RSA_SHA256,
    XMLSignature.ALGO_ID_SIGNATURE_RSA_SHA1 // TODO Burde vi fjerne sha1?
)
