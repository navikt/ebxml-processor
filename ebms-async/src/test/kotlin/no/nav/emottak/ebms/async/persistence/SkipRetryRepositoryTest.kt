package no.nav.emottak.ebms.async.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import no.nav.emottak.ebms.async.ebmsPostgres
import no.nav.emottak.ebms.async.persistence.repository.SkipRetryRepository
import no.nav.emottak.ebms.async.testConfiguration
import no.nav.emottak.utils.common.isValidUuid
import org.testcontainers.containers.PostgreSQLContainer
import kotlin.uuid.Uuid

class SkipRetryRepositoryTest : DescribeSpec({
    lateinit var dbContainer: PostgreSQLContainer<Nothing>
    lateinit var db: Database
    lateinit var skipRetryRepository: SkipRetryRepository

    beforeSpec {
        dbContainer = ebmsPostgres()
        dbContainer.start()
        db = Database(dbContainer.testConfiguration())
        db.migrate(db.dataSource)
        skipRetryRepository = SkipRetryRepository(db)
    }

    afterSpec {
        db.dataSource.close()
        dbContainer.stop()
    }

    afterEach {
        db.dataSource.connection.use { conn ->
            conn.createStatement().execute("DELETE FROM skip_retry")
        }
    }

    describe("Test of insert") {

        it("should insert a requestId") {
            getNumberOfRows(db) shouldBe 0
            skipRetryRepository.insert(Uuid.random().toString())
            getNumberOfRows(db) shouldBe 1
            skipRetryRepository.insert(Uuid.random().toString())
            getNumberOfRows(db) shouldBe 2
        }

        it("should ignore insert where requestId already exists") {
            getNumberOfRows(db) shouldBe 0
            val requestId = Uuid.random().toString()
            var inserted = skipRetryRepository.insert(requestId)
            inserted shouldBe true
            getNumberOfRows(db) shouldBe 1
            inserted = skipRetryRepository.insert(requestId)
            inserted shouldBe false
            getNumberOfRows(db) shouldBe 1
        }

        it("requestId as non-valid UUID should throw IllegalArgumentException") {
            shouldThrow<IllegalArgumentException> {
                skipRetryRepository.insert("not-uuid")
            }
        }
    }

    describe("Test of delete") {

        it("should delete a requestId") {
            getNumberOfRows(db) shouldBe 0
            val requestId = Uuid.random().toString()
            skipRetryRepository.insert(requestId)
            getNumberOfRows(db) shouldBe 1
            val deleted = skipRetryRepository.delete(requestId)
            deleted shouldBe true
            getNumberOfRows(db) shouldBe 0
        }

        it("should return false when requestId does not exist") {
            getNumberOfRows(db) shouldBe 0
            val deleted = skipRetryRepository.delete(Uuid.random().toString())
            deleted shouldBe false
            getNumberOfRows(db) shouldBe 0
        }

        it("should return false when requestId is not a valid UUID") {
            getNumberOfRows(db) shouldBe 0
            val deleted = skipRetryRepository.delete("not uuid")
            deleted shouldBe false
            getNumberOfRows(db) shouldBe 0
        }
    }

    describe("Test if getAll") {

        it("should return an empty list when table is empty") {
            skipRetryRepository.getAll().shouldBeEmpty()
        }

        it("should return list of UUIDs as String") {
            skipRetryRepository.getAll().shouldBeEmpty()
            skipRetryRepository.insert(Uuid.random().toString())
            skipRetryRepository.getAll().size shouldBe 1
            skipRetryRepository.insert(Uuid.random().toString())
            val list = skipRetryRepository.getAll()
            list.size shouldBe 2
            list[0].shouldBeInstanceOf<String>()
            list[0].isValidUuid() shouldBe true
        }
    }
})

fun getNumberOfRows(db: Database): Long {
    db.dataSource.connection.use { conn ->
        val resultSet = conn.createStatement().executeQuery("SELECT count(*) FROM skip_retry")
        resultSet.next()
        return resultSet.getLong(1)
    }
}
