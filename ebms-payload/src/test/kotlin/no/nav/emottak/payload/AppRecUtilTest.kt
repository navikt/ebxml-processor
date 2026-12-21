package no.nav.emottak.payload

import jakarta.xml.bind.JAXBContext
import no.kith.xmlstds.apprec._2004_11_21.AppRec
import no.kith.xmlstds.msghead._2006_05_24.CV
import no.kith.xmlstds.msghead._2006_05_24.Ident
import no.kith.xmlstds.msghead._2006_05_24.MsgHead
import no.kith.xmlstds.msghead._2006_05_24.Organisation
import no.nav.emottak.payload.apprec.AppRecErrorCode
import no.nav.emottak.payload.apprec.createNegativeApprec
import no.nav.emottak.payload.apprec.createPositiveApprec
import no.nav.emottak.payload.error.SignatureException
import no.nav.emottak.payload.util.marshal
import no.nav.emottak.payload.util.unmarshal
import no.nav.emottak.util.createDocument
import no.nav.emottak.util.getFirstChildElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class AppRecUtilTest {

    @Test
    fun `Create negative AppRec from exception`() {
        val msgHead = msgHeadWithReceiver("ENH")
        val originalMsgId = msgHead.msgInfo.msgId
        val originalSender = msgHead.msgInfo.sender.organisation.ident.first().id
        val originalReceiver = msgHead.msgInfo.receiver.organisation.ident.single().id
        val exception = RuntimeException("Oh no!")
        val apprec = createNegativeApprec(msgHead, exception)

        assertEquals(originalSender, apprec.receiver.hcp.inst.id)
        assertEquals(originalReceiver, apprec.sender.hcp.inst.id)
        assertEquals(originalMsgId, apprec.originalMsgId.id)
        assertEquals("2", apprec.status.v)
        assertEquals(AppRecErrorCode.X99.name, apprec.error.first().v)
        assertEquals("Oh no!", apprec.error.first().ot)
    }

    @Test
    fun `Create negative AppRec from SignatureException`() {
        val msgHead = msgHeadWithReceiver("ENH")
        val exception = SignatureException("Oh no!")
        val apprec = createNegativeApprec(msgHead, exception)

        assertEquals("2", apprec.status.v)
        assertEquals(AppRecErrorCode.S01.name, apprec.error.first().v)
        assertEquals("Oh no!", apprec.error.first().ot)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        value = [
            "sender;HER",
            "sender;ENH",
            "sender;HER,ENH",
            "sender;ENH,HER",
            "receiver;HER",
            "receiver;ENH",
            "receiver;HER,ENH",
            "receiver;ENH,HER"
        ]
    )
    fun `Negative AppRec parties mirror opposite MsgHead party identifiers`(party: String, identifierTypes: String) {
        val msgHead = msgHeadWithReceiver("ENH")
        val organisation = if (party == "sender") msgHead.msgInfo.receiver.organisation else msgHead.msgInfo.sender.organisation
        setOrganisationIdentifiers(organisation, identifierTypes)
        val apprec = createNegativeApprec(msgHead, RuntimeException("Oh no!"))
        val serializedApprec = unmarshal(marshal(apprec), AppRec::class.java)
        val inst = if (party == "sender") serializedApprec.sender.hcp.inst else serializedApprec.receiver.hcp.inst
        val expectedType = if ("ENH" in identifierTypes) "ENH" else "HER"
        val expectedIdent = organisation.ident.single { it.typeId.v == expectedType }

        assertEquals(organisation.organisationName, inst.name)
        assertEquals(expectedIdent.id, inst.id)
        assertEquals(expectedType, inst.typeId.v)
        assertEquals(
            if (expectedType == "HER") {
                "Identifikator fra Helsetjenesteenhetsregisteret (HER-id)"
            } else {
                "Organisasjonsnummeret i Enhetsregisteret"
            },
            inst.typeId.dn
        )
        if (organisation.ident.size == 2) {
            val additionalId = inst.additionalId.single()
            assertEquals(organisation.ident.single { it.typeId.v == "HER" }.id, additionalId.id)
            assertEquals("HER", additionalId.type.v)
            assertEquals("Identifikator fra Helsetjenesteenhetsregisteret (HER-id)", additionalId.type.dn)
        } else {
            assertEquals(0, inst.additionalId.size)
        }
        assertEquals(if (party == "sender") listOf("Elektronisk mottak") else emptyList(), inst.dept.map { it.name })
    }

    @ParameterizedTest
    @ValueSource(strings = ["HER", "ENH", "HER,ENH", "ENH,HER"])
    fun `Negative AppRec from sykemelding preserves organisation identifiers on both sides`(identifierTypes: String) {
        val msgHead = sykemeldingMsgHead()
        val types = identifierTypes.split(",")
        listOf(msgHead.msgInfo.sender.organisation, msgHead.msgInfo.receiver.organisation).forEach { organisation ->
            val identifiers = types.map { type -> organisation.ident.single { it.typeId.v == type } }
            organisation.ident.clear()
            organisation.ident.addAll(identifiers)
        }

        val apprec = unmarshal(marshal(createNegativeApprec(msgHead, SignatureException("Invalid Signature!"))), AppRec::class.java)
        val sender = apprec.sender.hcp.inst
        val receiver = apprec.receiver.hcp.inst
        val hasEnh = "ENH" in types
        val hasBoth = types.size == 2

        assertEquals("NAV IKT", sender.name)
        assertEquals(if (hasEnh) "990983291" else "79768", sender.id)
        assertEquals(if (hasEnh) "ENH" else "HER", sender.typeId.v)
        assertEquals(if (hasBoth) listOf("79768") else emptyList(), sender.additionalId.map { it.id })
        assertEquals(if (hasBoth) listOf("HER") else emptyList(), sender.additionalId.map { it.type.v })
        assertEquals("Elektronisk mottak", sender.dept.single().name)
        assertEquals(0, sender.hcPerson.size)

        assertEquals("Pridok Test 5", receiver.name)
        assertEquals(if (hasEnh) "999988914" else "8142326", receiver.id)
        assertEquals(if (hasEnh) "ENH" else "HER", receiver.typeId.v)
        assertEquals(if (hasBoth) listOf("8142326") else emptyList(), receiver.additionalId.map { it.id })
        assertEquals(if (hasBoth) listOf("HER") else emptyList(), receiver.additionalId.map { it.type.v })
        assertEquals(0, receiver.dept.size)
        assertEquals("8144442", receiver.hcPerson.single().id)
        assertEquals("HER", receiver.hcPerson.single().typeId.v)
        assertEquals("KVART GREVLING", receiver.hcPerson.single().name)
    }

    @ParameterizedTest
    @CsvSource("HER,8144442", "HPR,565505933")
    fun `Negative AppRec from sykemelding preserves healthcare professional identifier`(identifierType: String, expectedId: String) {
        val msgHead = sykemeldingMsgHead()
        val professional = msgHead.msgInfo.sender.organisation.healthcareProfessional
        professional.ident.removeIf { it.typeId.v != identifierType }

        val apprec = unmarshal(marshal(createNegativeApprec(msgHead, SignatureException("Invalid Signature!"))), AppRec::class.java)
        val person = apprec.receiver.hcp.inst.hcPerson.single()

        assertEquals(expectedId, person.id)
        assertEquals(identifierType, person.typeId.v)
        assertEquals("KVART GREVLING", person.name)
    }

    @Test
    fun `Negative AppRec from sykemelding references outer MsgHead and includes signature error`() {
        val msgHead = sykemeldingMsgHead()
        val apprec = unmarshal(marshal(createNegativeApprec(msgHead, SignatureException("Invalid Signature!"))), AppRec::class.java)

        assertEquals("042e41d8-c28a-4e04-b6e6-d3b4670d9558", apprec.originalMsgId.id)
        assertEquals("2026-04-15T09:12:12", apprec.originalMsgId.issueDate.toXMLFormat())
        assertEquals("SYKMELD", apprec.originalMsgId.msgType.v)
        assertEquals(msgHead.msgInfo.type.dn, apprec.originalMsgId.msgType.dn)
        assertEquals("2", apprec.status.v)
        assertEquals("Avvist", apprec.status.dn)
        val error = apprec.error.single()
        assertEquals(AppRecErrorCode.S01.name, error.v)
        assertEquals(AppRecErrorCode.S01.description, error.dn)
        assertEquals("2.16.578.1.12.4.1.1.8221", error.s)
        assertEquals("Invalid Signature!", error.ot)
    }

    @Test
    fun `Positive AppRec from sykemelding uses same party mapping without errors`() {
        val apprec = unmarshal(marshal(createPositiveApprec(sykemeldingMsgHead())), AppRec::class.java)

        assertEquals("1", apprec.status.v)
        assertEquals("OK", apprec.status.dn)
        assertEquals(0, apprec.error.size)
        assertEquals("990983291", apprec.sender.hcp.inst.id)
        assertEquals("ENH", apprec.sender.hcp.inst.typeId.v)
        assertEquals("79768", apprec.sender.hcp.inst.additionalId.single().id)
        assertEquals("HER", apprec.sender.hcp.inst.additionalId.single().type.v)
        assertEquals("999988914", apprec.receiver.hcp.inst.id)
        assertEquals("ENH", apprec.receiver.hcp.inst.typeId.v)
        assertEquals("8142326", apprec.receiver.hcp.inst.additionalId.single().id)
        assertEquals("HER", apprec.receiver.hcp.inst.additionalId.single().type.v)
        assertEquals("8144442", apprec.receiver.hcp.inst.hcPerson.single().id)
    }

    private fun sykemeldingMsgHead(): MsgHead {
        val document = this::class.java.classLoader.getResourceAsStream("xml/sykemelding.xml")!!.use { createDocument(it) }
        val msgHead = document.documentElement.getFirstChildElement()
        return JAXBContext.newInstance(MsgHead::class.java).createUnmarshaller().unmarshal(msgHead, MsgHead::class.java).value
    }

    private fun msgHeadWithReceiver(identifierTypes: String): MsgHead =
        unmarshal(String(this::class.java.classLoader.getResource("xml/egenandelforesporsel.xml")!!.readBytes()), MsgHead::class.java).also {
            val receiver = it.msgInfo.receiver.organisation
            receiver.organisationName = "NAV IKT"
            setOrganisationIdentifiers(receiver, identifierTypes)
        }

    private fun setOrganisationIdentifiers(organisation: Organisation, identifierTypes: String) {
        organisation.ident.clear()
        identifierTypes.split(",").forEach { type ->
            organisation.ident.add(
                Ident().apply {
                    id = if (type == "HER") "79768" else "990983291"
                    typeId = CV().apply { v = type }
                }
            )
        }
    }
}
