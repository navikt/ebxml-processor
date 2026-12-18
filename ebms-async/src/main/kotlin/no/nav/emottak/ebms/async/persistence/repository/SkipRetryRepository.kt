package no.nav.emottak.ebms.async.persistence.repository

import no.nav.emottak.ebms.async.persistence.Database
import no.nav.emottak.ebms.async.persistence.table.SkipRetryTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class SkipRetryRepository(private val database: Database) {

    fun insert(requestId: String): Boolean = transaction(database.db) {
        val id = requestId.toUuid() ?: throw IllegalArgumentException("Request-ID must be valid UUID!")
        SkipRetryTable.insertIgnore {
            it[SkipRetryTable.requestId] = id
        }.insertedCount == 1
    }

    fun delete(requestId: String): Boolean = transaction(database.db) {
        val id = requestId.toUuid() ?: return@transaction false
        SkipRetryTable.deleteWhere {
            SkipRetryTable.requestId eq id
        } == 1
    }

    fun getAll() = transaction(database.db) {
        SkipRetryTable.selectAll().map {
            it[SkipRetryTable.requestId].toString()
        }
    }

    private fun String.toUuid() =
        try {
            Uuid.parse(this)
        } catch (_: IllegalArgumentException) { null }
}
