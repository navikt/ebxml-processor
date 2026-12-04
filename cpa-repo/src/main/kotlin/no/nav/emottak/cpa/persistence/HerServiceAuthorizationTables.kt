package no.nav.emottak.cpa.persistence

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.javatime.timestamp

object HerServiceAuthorizationTable : Table("her_service_authorization") {
    val herId = long("her_id")
    val revision = long("revision")
    val modifiedAt = timestamp("modified_at")
    override val primaryKey = PrimaryKey(herId)
}

object HerServiceGrantTable : Table("her_service_grant") {
    val herId = long("her_id").references(HerServiceAuthorizationTable.herId)
    val service = text("service")
    override val primaryKey = PrimaryKey(herId, service)
}

object HerServiceAuthorizationHistoryTable : Table("her_service_authorization_history") {
    val herId = long("her_id").references(HerServiceAuthorizationTable.herId)
    val revision = long("revision")
    val previousServices = kotlinxJson("previous_services", ListSerializer(String.serializer()))
    val services = kotlinxJson("services", ListSerializer(String.serializer()))
    val actor = text("actor")
    val modifiedAt = timestamp("modified_at")
    val changeSource = enumerationByName<HerServiceAuthorizationSource>("source", 16)
    val sourceCpaIds = kotlinxJson("source_cpa_ids", ListSerializer(String.serializer()))
    override val primaryKey = PrimaryKey(herId, revision)
}
