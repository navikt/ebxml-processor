package no.nav.emottak.payload.ocspstatus

import com.sksamuel.hoplite.ConfigLoaderBuilder
import com.sksamuel.hoplite.ExperimentalHoplite
import com.sksamuel.hoplite.addResourceSource
import no.nav.emottak.util.ConfigurationType
import no.nav.emottak.util.KeyStoreConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

internal data class SigneringConfig(val signering: List<KeyStoreConfiguration>)

class OCSPConfigTest {
    @TempDir
    lateinit var tempDir: Path

    @OptIn(ExperimentalHoplite::class)
    @Test
    fun `production Commfides config reads mounted p12 and direct secret password`() {
        val path = tempDir.resolve("NAV_UNID.2024.12.04.p12")
        val contents = byteArrayOf(1, 2, 3)
        Files.write(path, contents)
        val properties = mapOf(
            "COMMFIDES_UNID_OCSP_2024_PATH" to path.toString(),
            "COMMFIDES_UNID_OCSP_2024_CREDENTIALS" to "test-secret-password"
        ) + listOf(
            "VIRKSOMHETSSERTIFIKAT_PATH",
            "VIRKSOMHETSSERTIFIKAT_SIGNERING_2022",
            "VIRKSOMHETSSERTIFIKAT_SIGNERING_2025",
            "VIRKSOMHETSSERTIFIKAT_DEKRYPTERING_2022",
            "VIRKSOMHETSSERTIFIKAT_DEKRYPTERING_2025",
            "VIRKSOMHETSSERTIFIKAT_CREDENTIALS_2022",
            "VIRKSOMHETSSERTIFIKAT_CREDENTIALS_2025"
        ).associateWith { "unused-$it" }
        properties.forEach { (key, value) -> System.setProperty(key, value) }

        val commfidesEntry = try {
            ConfigLoaderBuilder.default()
                .addResourceSource("/application_prod.conf")
                .withExplicitSealedTypes()
                .build()
                .loadConfigOrThrow<SigneringConfig>()
                .signering
                .single { it.fileResource == path.toString() }
        } finally {
            properties.keys.forEach(System::clearProperty)
        }

        assertEquals(ConfigurationType.FILE, commfidesEntry.type)
        assertEquals(path.toString(), commfidesEntry.path)
        val config = commfidesEntry.resolveKeyStoreConfiguration()
        assertEquals("PKCS12", config.keyStoreType)
        assertContentEquals("test-secret-password".toCharArray(), config.keyStorePass)
        config.keyStoreFile.use { assertContentEquals(contents, it.readBytes()) }
    }
}
