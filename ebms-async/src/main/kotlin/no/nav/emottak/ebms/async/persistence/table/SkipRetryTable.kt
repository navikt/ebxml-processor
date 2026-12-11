package no.nav.emottak.ebms.async.persistence.table

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.javatime.timestamp
import java.time.Instant
import kotlin.uuid.Uuid

object SkipRetryTable : Table("skip_retry") {
    val requestId: Column<Uuid> = uuid("request_id")
    val savedAt: Column<Instant> = timestamp("saved_at")

    override val primaryKey = PrimaryKey(requestId)
}
