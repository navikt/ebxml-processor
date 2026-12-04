package no.nav.emottak.cpa.persistence

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.time.temporal.ChronoUnit

data class HerServiceAuthorization(
    val herId: Long,
    val services: Set<String>,
    val revision: Long,
    val modifiedAt: Instant
)

enum class HerServiceAuthorizationSource { MANUAL, CPA_IMPORT }

data class HerServiceAuthorizationChange(
    val herId: Long,
    val revision: Long,
    val previousServices: Set<String>,
    val services: Set<String>,
    val actor: String,
    val modifiedAt: Instant,
    val source: HerServiceAuthorizationSource,
    val sourceCpaIds: Set<String>
)

class HerServiceAuthorizationConflictException(val herId: Long, val expectedRevision: Long?) :
    Exception("Service authorization for HER $herId no longer matches expected revision $expectedRevision")

class HerServiceAuthorizationRepository(private val database: Database) {
    fun find(herId: Long): HerServiceAuthorization? {
        require(herId > 0) { "HER ID must be positive" }
        return transaction(database.db) {
            val rows = HerServiceAuthorizationTable.leftJoin(HerServiceGrantTable)
                .selectAll()
                .where { HerServiceAuthorizationTable.herId eq herId }
                .toList()
            rows.firstOrNull()?.let { row ->
                HerServiceAuthorization(
                    herId,
                    rows.mapNotNull { it.getOrNull(HerServiceGrantTable.service) }.toSet(),
                    row[HerServiceAuthorizationTable.revision],
                    row[HerServiceAuthorizationTable.modifiedAt]
                )
            }
        }
    }

    fun hasService(herId: Long, service: String): Boolean {
        require(herId > 0) { "HER ID must be positive" }
        require(service.isNotBlank()) { "Service must not be blank" }
        return transaction(database.db) {
            !HerServiceGrantTable.selectAll()
                .where { (HerServiceGrantTable.herId eq herId) and (HerServiceGrantTable.service eq service) }
                .empty()
        }
    }

    // A null expected revision means create-only, including for CPA initialization.
    fun replace(
        herId: Long,
        services: Set<String>,
        expectedRevision: Long?,
        actor: String,
        source: HerServiceAuthorizationSource = HerServiceAuthorizationSource.MANUAL,
        sourceCpaIds: Set<String> = emptySet()
    ): HerServiceAuthorization {
        require(herId > 0) { "HER ID must be positive" }
        require(expectedRevision == null || expectedRevision in 1 until Long.MAX_VALUE) { "Invalid expected revision" }
        require(services.all { it.isNotBlank() }) { "Services must not be blank" }
        require(actor.isNotBlank()) { "Actor must not be blank" }
        require(sourceCpaIds.all { it.isNotBlank() }) { "Source CPA IDs must not be blank" }
        require((source == HerServiceAuthorizationSource.CPA_IMPORT) == sourceCpaIds.isNotEmpty()) {
            "CPA imports require source CPA IDs; manual changes must not specify them"
        }
        require(source != HerServiceAuthorizationSource.CPA_IMPORT || expectedRevision == null) {
            "CPA imports must not replace initialized authorization"
        }
        val newServices = services.toSortedSet()
        val cpaIds = sourceCpaIds.toSortedSet()
        return transaction(database.db) {
            val modifiedAt = Instant.now().truncatedTo(ChronoUnit.MICROS)
            val revision = expectedRevision?.plus(1) ?: 1L
            val changed = if (expectedRevision == null) {
                HerServiceAuthorizationTable.insertIgnore {
                    it[HerServiceAuthorizationTable.herId] = herId
                    it[HerServiceAuthorizationTable.revision] = revision
                    it[HerServiceAuthorizationTable.modifiedAt] = modifiedAt
                }.insertedCount
            } else {
                HerServiceAuthorizationTable.update({
                    (HerServiceAuthorizationTable.herId eq herId) and
                        (HerServiceAuthorizationTable.revision eq expectedRevision)
                }) {
                    it[HerServiceAuthorizationTable.revision] = revision
                    it[HerServiceAuthorizationTable.modifiedAt] = modifiedAt
                }
            }
            if (changed != 1) {
                throw HerServiceAuthorizationConflictException(herId, expectedRevision)
            }
            // The insert/update locks the parent row, serializing grant and history changes for this HER.
            val previousServices = HerServiceGrantTable.selectAll()
                .where { HerServiceGrantTable.herId eq herId }
                .map { it[HerServiceGrantTable.service] }
                .sorted()
            HerServiceGrantTable.deleteWhere { HerServiceGrantTable.herId eq herId }
            newServices.forEach { service ->
                HerServiceGrantTable.insert {
                    it[HerServiceGrantTable.herId] = herId
                    it[HerServiceGrantTable.service] = service
                }
            }
            HerServiceAuthorizationHistoryTable.insert {
                it[HerServiceAuthorizationHistoryTable.herId] = herId
                it[HerServiceAuthorizationHistoryTable.revision] = revision
                it[HerServiceAuthorizationHistoryTable.previousServices] = previousServices
                it[HerServiceAuthorizationHistoryTable.services] = newServices.toList()
                it[HerServiceAuthorizationHistoryTable.actor] = actor
                it[HerServiceAuthorizationHistoryTable.modifiedAt] = modifiedAt
                it[HerServiceAuthorizationHistoryTable.changeSource] = source
                it[HerServiceAuthorizationHistoryTable.sourceCpaIds] = cpaIds.toList()
            }
            HerServiceAuthorization(herId, newServices, revision, modifiedAt)
        }
    }

    fun history(herId: Long): List<HerServiceAuthorizationChange> {
        require(herId > 0) { "HER ID must be positive" }
        return transaction(database.db) {
            HerServiceAuthorizationHistoryTable.selectAll()
                .where { HerServiceAuthorizationHistoryTable.herId eq herId }
                .orderBy(HerServiceAuthorizationHistoryTable.revision, SortOrder.ASC)
                .map {
                    HerServiceAuthorizationChange(
                        it[HerServiceAuthorizationHistoryTable.herId],
                        it[HerServiceAuthorizationHistoryTable.revision],
                        it[HerServiceAuthorizationHistoryTable.previousServices].toSet(),
                        it[HerServiceAuthorizationHistoryTable.services].toSet(),
                        it[HerServiceAuthorizationHistoryTable.actor],
                        it[HerServiceAuthorizationHistoryTable.modifiedAt],
                        it[HerServiceAuthorizationHistoryTable.changeSource],
                        it[HerServiceAuthorizationHistoryTable.sourceCpaIds].toSet()
                    )
                }
        }
    }
}
