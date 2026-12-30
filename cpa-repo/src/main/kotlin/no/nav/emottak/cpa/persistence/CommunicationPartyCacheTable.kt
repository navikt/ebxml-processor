package no.nav.emottak.cpa.persistence

import no.nav.emottak.cpa.nhn.adresseregisteret.model.Certificate
import no.nav.emottak.cpa.nhn.adresseregisteret.model.CommunicationParty
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.javatime.timestamp
import java.time.Instant

object CommunicationPartyCacheTable : Table("communication_party_cache") {
    val herId: Column<Long> = long("her_id")
    val communicationParty: Column<CommunicationParty?> =
        kotlinxJson("communication_party", CommunicationParty.serializer()).nullable()
    val signingCert: Column<Certificate?> =
        kotlinxJson("signing_cert", Certificate.serializer()).nullable()
    val encryptionCert: Column<Certificate?> =
        kotlinxJson("encryption_cert", Certificate.serializer()).nullable()
    val lastUpdated: Column<Instant> = timestamp("last_updated")
    override val primaryKey = PrimaryKey(herId)
}
