package no.nav.emottak.payload.apprec

import no.kith.xmlstds.apprec._2004_11_21.AppRec
import no.kith.xmlstds.apprec._2004_11_21.AppRec.Receiver
import no.kith.xmlstds.apprec._2004_11_21.CS
import no.kith.xmlstds.apprec._2004_11_21.CV
import no.kith.xmlstds.apprec._2004_11_21.HCP
import no.kith.xmlstds.apprec._2004_11_21.HCPerson
import no.kith.xmlstds.apprec._2004_11_21.ObjectFactory
import no.kith.xmlstds.msghead._2006_05_24.HealthcareProfessional
import no.kith.xmlstds.msghead._2006_05_24.Ident
import no.kith.xmlstds.msghead._2006_05_24.MsgHead
import no.kith.xmlstds.msghead._2006_05_24.MsgInfo
import no.kith.xmlstds.msghead._2006_05_24.Organisation
import no.nav.emottak.payload.apprec.message.AppRecErrorCode
import no.nav.emottak.util.toXMLGregorianCalendar
import org.apache.commons.lang3.StringUtils
import java.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val objectFactory = ObjectFactory()
private const val OID_8221 = "2.16.578.1.12.4.1.1.8221"
private const val VERSION_1_0 = "1.0 2004-11-21"

private const val APPREC = "APPREC"
private const val APPLIKASJONSKVITTERING = "Applikasjonskvittering"

private const val DEPT_NAME = "Elektronisk mottak"

private const val OK_VALUE = "1"
private const val OK_DESCRIPTION = "OK"
private const val NOK_VALUE = "2"
private const val NOK_DESCRIPTION = "Avvist"

fun createPositiveApprec(msgHead: MsgHead): AppRec = createBaseApprec(msgHead).also {
    it.status = createCS(OK_VALUE, OK_DESCRIPTION)
}

fun createNegativeApprec(msgHead: MsgHead, exception: Exception): AppRec = createBaseApprec(msgHead).also {
    it.status = createCS(NOK_VALUE, NOK_DESCRIPTION)
    it.error.add(createApprecError(AppRecErrorCode.getCode(exception), exception.message))
}

@OptIn(ExperimentalUuidApi::class)
private fun createBaseApprec(msgHead: MsgHead): AppRec = objectFactory.createAppRec().also { apprec ->
    apprec.genDate = Instant.now().toXMLGregorianCalendar()
    apprec.id = Uuid.random().toString()
    apprec.miGversion = VERSION_1_0
    apprec.msgType = createCS(APPREC, APPLIKASJONSKVITTERING)
    apprec.originalMsgId = createOriginalMessageId(msgHead.msgInfo)
    apprec.receiver = createReceiver(msgHead.msgInfo)
    apprec.sender = createSender(msgHead.msgInfo)
}

private fun createApprecError(errorCode: AppRecErrorCode, detaljertFeil: String? = null): CV = objectFactory.createCV().also {
    it.s = OID_8221
    it.v = errorCode.name
    it.dn = errorCode.description
    it.ot = detaljertFeil
}

private fun createReceiver(msgInfo: MsgInfo): Receiver = objectFactory.createAppRecReceiver().apply {
    hcp = createHealthCareProfessional(msgInfo.sender.organisation)
}

private fun createHealthCareProfessional(org: Organisation): HCP {
    val herIdent = org.ident.firstOrNull { it.typeId.v == OrgUnit.HER.name }
    val enhIdent = org.ident.firstOrNull { it.typeId.v == OrgUnit.ENH.name }
    val ident = herIdent ?: enhIdent ?: org.ident.getPreferredIdent()
    return createHealthCareProfessional(ident.id, org.organisationName, OrgUnit.valueOf(ident.typeId.v), org.healthcareProfessional).apply {
        if (herIdent != null && enhIdent != null) {
            inst.additionalId.add(
                objectFactory.createAdditionalId().also { additionalId ->
                    additionalId.id = enhIdent.id
                    additionalId.type = createCS(OrgUnit.ENH.name, OrgUnit.ENH.description)
                }
            )
        }
    }
}

private fun createHealthCareProfessional(id: String, name: String, orgUnit: OrgUnit, healthcareProfessional: HealthcareProfessional? = null): HCP =
    objectFactory.createHCP().apply {
        inst = objectFactory.createInst().apply {
            this.id = id
            this.name = name
            this.typeId = createCS(orgUnit.name, orgUnit.description)
            if (healthcareProfessional != null) {
                hcPerson.add(createHCPerson(healthcareProfessional))
            }
        }
    }

private fun createHCPerson(healthcareProfessional: HealthcareProfessional): HCPerson =
    objectFactory.createHCPerson().apply {
        val ident: Ident = healthcareProfessional.ident.getPreferredIdent()
        id = ident.id
        typeId = createCS(ident.typeId.v)
        name = StringUtils.normalizeSpace(
            StringUtils.join(
                listOf(
                    healthcareProfessional.givenName,
                    healthcareProfessional.middleName,
                    healthcareProfessional.familyName
                ),
                ' '
            )
        )
    }

private fun createSender(msgInfo: MsgInfo): AppRec.Sender =
    objectFactory.createAppRecSender().apply {
        hcp = createHealthCareProfessional(msgInfo.receiver.organisation).apply {
            inst.dept.add(objectFactory.createDept().apply { name = DEPT_NAME })
        }
    }

private fun createOriginalMessageId(msgInfo: MsgInfo) = objectFactory.createOriginalMsgId().also {
    it.id = msgInfo.msgId
    it.issueDate = msgInfo.genDate
    it.msgType = createCS(msgInfo.type.v, msgInfo.type.dn)
}

private fun createCS(v: String, dn: String? = null): CS = objectFactory.createCS().apply {
    this.v = v
    if (dn != null) this.dn = dn
}

private fun List<Ident>.getPreferredIdent(): Ident =
    this.firstOrNull { it.typeId.v == OrgUnit.ENH.name }
        ?: this.firstOrNull { it.typeId.v == OrgUnit.HER.name }
        ?: this.firstOrNull() ?: throw RuntimeException("Ident liste tom, dette skal ikke skje!")

private enum class OrgUnit(val description: String) {
    ENH("Organisasjonsnummeret i Enhetsregisteret"),
    HER("Identifikator fra Helsetjenesteenhetsregisteret (HER-id)"),
    LIN("Lokal identifikator for institusjoner");
}
