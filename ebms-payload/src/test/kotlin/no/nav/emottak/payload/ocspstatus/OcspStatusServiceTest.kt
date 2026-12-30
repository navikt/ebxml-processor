package no.nav.emottak.payload.ocspstatus

import io.ktor.client.HttpClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import no.nav.emottak.crypto.KeyStoreConfig
import no.nav.emottak.crypto.KeyStoreManager
import no.nav.emottak.validering.sertifikat.CertificateAuthority
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cert.ocsp.OCSPReq
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OcspStatusServiceTest {
    private val buypassIssuerKey = keyPair()
    private val buypassIssuer = certificate(
        "CN=Buypass Class 3 CA G2 HT Business,O=Buypass AS,OID.2.5.4.97=NTRNO-983163327,C=NO",
        buypassIssuerKey
    )
    private val buypassKey = keyPair()
    private val buypassSigner = certificate("CN=NAV Buypass signer", buypassKey, buypassIssuer, buypassIssuerKey)
    private val commfidesIssuerKey = keyPair()
    private val commfidesIssuer = certificate(
        "CN=Commfides Natural Person - G3,OID.2.5.4.97=NTRNO-988312495,O=Commfides Norge AS,C=NO",
        commfidesIssuerKey
    )
    private val commfidesSigningIssuerKey = keyPair()
    private val commfidesSigningIssuer = certificate("C=NO,O=Commfides Norge AS,CN=Commfides MISC256", commfidesSigningIssuerKey)
    private val commfidesKey = keyPair()
    private val commfidesSigner = certificate("CN=NAV Commfides UNID signer", commfidesKey, commfidesSigningIssuer, commfidesSigningIssuerKey)
    private val commfidesPersonKey = keyPair()
    private val commfidesPerson = certificate("CN=Commfides end user,C=NO", commfidesPersonKey, commfidesIssuer, commfidesIssuerKey)
    private val decoyKey = keyPair()
    private val decoySigner = certificate("CN=Commfides non-UNID signer", decoyKey, commfidesIssuer, commfidesIssuerKey)
    private val buypassStore = keyStore("buypass", buypassKey, buypassSigner, buypassIssuer)
    private val commfidesStore = keyStore("commfides", commfidesKey, commfidesSigner, commfidesSigningIssuer)
    private val decoyStore = keyStore("decoy", decoyKey, decoySigner, commfidesIssuer)
    private val trustStore = KeyStoreManager(
        keyStore("buypass-issuer", buypassIssuerKey, buypassIssuer, additionalCertificate = commfidesIssuer)
    )
    private val url = "https://ocsp.example.test"
    private val encodedRequest = slot<ByteArray>()

    @Test
    fun `Commfides requests use the MISC256 signing key and identify the end-user certificate`() = runBlocking {
        val service = service("COMMFIDES")

        sendRequest(service, commfidesPerson)

        assertSignedBy(commfidesSigner)
        val certId = OCSPReq(encodedRequest.captured).requestList.single().certID
        assertEquals(commfidesPerson.serialNumber, certId.serialNumber)
        val digestCalculatorProvider = JcaDigestCalculatorProviderBuilder().setProvider(BouncyCastleProvider()).build()
        assertTrue(certId.matchesIssuer(JcaX509CertificateHolder(commfidesIssuer), digestCalculatorProvider))
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["BUYPASS"])
    fun `Buypass and unspecified CAs use the Buypass signing key in a shared keystore`(caIssuer: String?) = runBlocking {
        val service = service(caIssuer)

        sendRequest(service)

        assertSignedBy(buypassSigner)
    }

    @Test
    fun `Commfides request carries its own chain when keystores share an alias`() = runBlocking {
        val service = service(
            "COMMFIDES",
            KeyStoreManager(
                keyStore("1", buypassKey, buypassSigner, buypassIssuer),
                keyStore("1", commfidesKey, commfidesSigner, commfidesSigningIssuer)
            )
        )

        sendRequest(service, commfidesPerson)

        assertSignedBy(commfidesSigner)
    }

    @Test
    fun `Buypass request carries its own chain when keystores share an alias`() = runBlocking {
        val service = service(
            "BUYPASS",
            KeyStoreManager(
                keyStore("1", commfidesKey, commfidesSigner, commfidesSigningIssuer),
                keyStore("1", buypassKey, buypassSigner, buypassIssuer)
            )
        )

        sendRequest(service)

        assertSignedBy(buypassSigner)
    }

    @Test
    fun `missing Commfides MISC256 key does not fall back to another signing key`() = runBlocking {
        val service = service("COMMFIDES", KeyStoreManager(buypassStore, decoyStore))

        val exception = assertFailsWith<OcspUnavailableException> {
            service.getOCSPStatus(commfidesPerson)
        }

        assertTrue(exception.cause?.cause?.message.orEmpty().contains("Expected exactly one Commfides OCSP signing certificate"))
        coVerify(exactly = 0) { service.postOCSPRequest(any(), any()) }
    }

    @Test
    fun `ambiguous Commfides MISC256 keys fail instead of choosing arbitrarily`() = runBlocking {
        val secondKey = keyPair()
        val secondSigner = certificate("CN=Second UNID signer", secondKey, commfidesSigningIssuer, commfidesSigningIssuerKey)
        val service = service(
            "COMMFIDES",
            KeyStoreManager(buypassStore, commfidesStore, keyStore("second", secondKey, secondSigner, commfidesSigningIssuer))
        )

        assertFailsWith<OcspUnavailableException> { service.getOCSPStatus(commfidesPerson) }

        coVerify(exactly = 0) { service.postOCSPRequest(any(), any()) }
    }

    private fun service(
        caIssuer: String?,
        signingStore: KeyStoreManager = KeyStoreManager(buypassStore, decoyStore, commfidesStore)
    ): OcspStatusService {
        val certificateIssuer = if (caIssuer == "COMMFIDES") commfidesIssuer else buypassIssuer
        val service = spyk(
            OcspStatusService(
                httpClient = mockk<HttpClient>(),
                signingKeyStoreManager = signingStore,
                trustStore = trustStore,
                caList = listOf(CertificateAuthority(certificateIssuer.subjectX500Principal.name, caIssuer, url))
            )
        )
        coEvery { service.postOCSPRequest(url, capture(encodedRequest)) } throws
            OcspUnavailableException("Test transport stopped after capturing request")
        return service
    }

    private suspend fun sendRequest(service: OcspStatusService, certificate: X509Certificate = buypassSigner) {
        val exception = assertFailsWith<OcspUnavailableException> {
            service.getOCSPStatus(certificate)
        }
        assertEquals("Test transport stopped after capturing request", exception.message)
    }

    private fun assertSignedBy(signer: X509Certificate) {
        val request = OCSPReq(encodedRequest.captured)
        assertTrue(request.isSigned)
        assertTrue(request.isSignatureValid(JcaContentVerifierProviderBuilder().build(signer.publicKey)))
        assertContentEquals(signer.encoded, request.certs.first().encoded)
        val expectedIssuer = if (signer == commfidesSigner) commfidesSigningIssuer else buypassIssuer
        assertContentEquals(expectedIssuer.encoded, request.certs.last().encoded)
        assertEquals(X500Name(signer.subjectX500Principal.name), X500Name.getInstance(request.requestorName.name))
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun certificate(subject: String, key: KeyPair, ca: X509Certificate? = null, caKey: KeyPair = key): X509Certificate {
        val now = Date()
        val builder = JcaX509v3CertificateBuilder(
            ca?.let { X500Name.getInstance(it.subjectX500Principal.encoded) } ?: X500Name(subject),
            BigInteger(128, java.security.SecureRandom()),
            Date(now.time - 60_000),
            Date(now.time + 3_600_000),
            X500Name(subject),
            key.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(if (ca == null) key.private else caKey.private)
        return JcaX509CertificateConverter().setProvider(BouncyCastleProvider()).getCertificate(builder.build(signer))
    }

    private fun keyStore(
        alias: String,
        key: KeyPair,
        certificate: X509Certificate,
        ca: X509Certificate? = null,
        additionalCertificate: X509Certificate? = null
    ): KeyStoreConfig {
        val password = "test-password".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            val chain = if (ca == null) arrayOf(certificate) else arrayOf(certificate, ca)
            setKeyEntry(alias, key.private, password, chain)
            additionalCertificate?.let { setCertificateEntry("additional", it) }
        }
        val bytes = ByteArrayOutputStream().also { store.store(it, password) }.toByteArray()
        return object : KeyStoreConfig {
            override val keyStoreFile get() = ByteArrayInputStream(bytes)
            override val keyStorePass = password
            override val keyStoreType = "PKCS12"
        }
    }
}
