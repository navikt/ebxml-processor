package no.nav.emottak.cpa.persistence

import no.nav.emottak.cpa.databasetest.PostgresTest
import no.nav.emottak.cpa.nhn.adresseregisteret.model.CommunicationParty
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HerServiceAuthorizationRepositoryTest : PostgresTest() {
    private val herId = 8141253L
    private val repository get() = HerServiceAuthorizationRepository(postgres)

    @AfterEach
    fun cleanup() {
        transaction(postgres.db) {
            HerServiceAuthorizationHistoryTable.deleteAll()
            HerServiceGrantTable.deleteAll()
            HerServiceAuthorizationTable.deleteAll()
            CommunicationPartyCacheTable.deleteAll()
        }
    }

    @Test
    fun `unknown HER has no authorization grants or history`() {
        assertNull(repository.find(herId))
        assertFalse(repository.hasService(herId, "Sykmelding"))
        assertTrue(repository.history(herId).isEmpty())
    }

    @Test
    fun `create replace and clear preserve revisions and complete history`() {
        val initial = repository.replace(herId, setOf("Sykmelding", "Legemelding"), null, "operator-1")
        assertEquals(initial, repository.find(herId))
        assertEquals(1L, initial.revision)
        assertTrue(repository.hasService(herId, "Sykmelding"))
        assertFalse(repository.hasService(herId + 1, "Sykmelding"))

        val updated = repository.replace(herId, setOf("Legemelding"), initial.revision, "operator-2")
        assertEquals(updated, repository.find(herId))
        assertEquals(2L, updated.revision)
        assertFalse(repository.hasService(herId, "Sykmelding"))
        assertTrue(repository.hasService(herId, "Legemelding"))

        val cleared = repository.replace(herId, emptySet(), updated.revision, "operator-3")
        assertEquals(cleared, assertNotNull(repository.find(herId)))
        assertEquals(3L, cleared.revision)
        assertTrue(cleared.services.isEmpty())
        assertFalse(repository.hasService(herId, "Legemelding"))

        assertEquals(
            listOf(
                HerServiceAuthorizationChange(
                    herId,
                    1,
                    emptySet(),
                    initial.services,
                    "operator-1",
                    initial.modifiedAt,
                    HerServiceAuthorizationSource.MANUAL,
                    emptySet()
                ),
                HerServiceAuthorizationChange(
                    herId,
                    2,
                    initial.services,
                    updated.services,
                    "operator-2",
                    updated.modifiedAt,
                    HerServiceAuthorizationSource.MANUAL,
                    emptySet()
                ),
                HerServiceAuthorizationChange(
                    herId,
                    3,
                    updated.services,
                    emptySet(),
                    "operator-3",
                    cleared.modifiedAt,
                    HerServiceAuthorizationSource.MANUAL,
                    emptySet()
                )
            ),
            repository.history(herId)
        )
    }

    @Test
    fun `stale revision and create-only conflicts leave grants and history unchanged`() {
        val initial = repository.replace(herId, setOf("Sykmelding"), null, "operator")
        for (revision in listOf(null, 2L)) {
            assertThrows<HerServiceAuthorizationConflictException> {
                repository.replace(herId, setOf("Legemelding"), revision, "other-operator")
            }
        }
        assertThrows<HerServiceAuthorizationConflictException> {
            repository.replace(herId + 1, setOf("Legemelding"), 1L, "operator")
        }
        assertEquals(initial, repository.find(herId))
        assertEquals(1, repository.history(herId).size)
        assertNull(repository.find(herId + 1))
    }

    @Test
    fun `import records provenance but cannot overwrite initialized or cleared grants`() {
        val imported = repository.replace(
            herId,
            setOf("Sykmelding"),
            null,
            "operator",
            HerServiceAuthorizationSource.CPA_IMPORT,
            setOf("cpa-2", "cpa-'1")
        )
        val change = repository.history(herId).single()
        assertEquals(HerServiceAuthorizationSource.CPA_IMPORT, change.source)
        assertEquals(setOf("cpa-2", "cpa-'1"), change.sourceCpaIds)
        assertThrows<HerServiceAuthorizationConflictException> {
            repository.replace(
                herId,
                setOf("Legemelding"),
                null,
                "operator",
                HerServiceAuthorizationSource.CPA_IMPORT,
                setOf("cpa-3")
            )
        }
        assertThrows<IllegalArgumentException> {
            repository.replace(
                herId,
                setOf("Legemelding"),
                imported.revision,
                "operator",
                HerServiceAuthorizationSource.CPA_IMPORT,
                setOf("cpa-3")
            )
        }
        val cleared = repository.replace(herId, emptySet(), imported.revision, "operator")
        assertThrows<HerServiceAuthorizationConflictException> {
            repository.replace(
                herId,
                setOf("Sykmelding"),
                null,
                "operator",
                HerServiceAuthorizationSource.CPA_IMPORT,
                setOf("cpa-3")
            )
        }
        assertEquals(cleared, repository.find(herId))
        assertEquals(2, repository.history(herId).size)
    }

    @Test
    fun `cache lifecycle and CPA deletion do not change authorization`() {
        val authorization = repository.replace(herId, setOf("Sykmelding"), null, "operator")
        val cache = CommunicationPartyCacheRepository(postgres)
        cache.upsertCommunicationParty(herId, CommunicationParty(herId, name = "Partner", type = "Organization"))
        cache.upsertCommunicationParty(herId, CommunicationParty(herId, name = "Updated partner", type = "Organization"))
        assertNull(CommunicationPartyCacheRepository(postgres, Duration.ofDays(-1)).findCommunicationParty(herId))
        transaction(postgres.db) { CommunicationPartyCacheTable.deleteAll() }
        CPARepository(postgres).deleteAll()

        assertEquals(authorization, HerServiceAuthorizationRepository(postgres).find(herId))
        assertEquals(1, repository.history(herId).size)
    }

    @Test
    fun `failed history insert rolls back revision and grant changes`() {
        val initial = repository.replace(herId, setOf("Sykmelding"), null, "operator")
        transaction(postgres.db) {
            HerServiceAuthorizationHistoryTable.insert {
                it[HerServiceAuthorizationHistoryTable.herId] = this@HerServiceAuthorizationRepositoryTest.herId
                it[revision] = 2L
                it[previousServices] = listOf("Sykmelding")
                it[services] = emptyList()
                it[actor] = "conflicting-history"
                it[modifiedAt] = initial.modifiedAt
                it[changeSource] = HerServiceAuthorizationSource.MANUAL
                it[sourceCpaIds] = emptyList()
            }
        }
        val history = repository.history(herId)
        assertThrows<ExposedSQLException> {
            repository.replace(herId, setOf("Legemelding"), initial.revision, "operator")
        }
        assertEquals(initial, repository.find(herId))
        assertEquals(history, repository.history(herId))
    }

    @Test
    fun `concurrent creates and updates each allow only one writer`() {
        val created = raceUpdates(null)
        assertEquals(1L, created.revision)
        val updated = raceUpdates(created.revision)
        assertEquals(2L, updated.revision)
        assertEquals(updated, repository.find(herId))
        assertEquals(listOf(1L, 2L), repository.history(herId).map { it.revision })
        assertEquals(created.services, repository.history(herId).last().previousServices)
    }

    @Test
    fun `invalid input is rejected without creating state`() {
        assertThrows<IllegalArgumentException> { repository.replace(0, emptySet(), null, "operator") }
        assertThrows<IllegalArgumentException> { repository.replace(herId, setOf(" "), null, "operator") }
        assertThrows<IllegalArgumentException> { repository.replace(herId, emptySet(), null, " ") }
        for (revision in listOf(0L, -1L, Long.MAX_VALUE)) {
            assertThrows<IllegalArgumentException> { repository.replace(herId, emptySet(), revision, "operator") }
        }
        assertThrows<IllegalArgumentException> {
            repository.replace(herId, emptySet(), null, "operator", HerServiceAuthorizationSource.CPA_IMPORT)
        }
        assertThrows<IllegalArgumentException> {
            repository.replace(herId, emptySet(), null, "operator", sourceCpaIds = setOf("cpa"))
        }
        assertNull(repository.find(herId))
        assertTrue(repository.history(herId).isEmpty())
    }

    private fun raceUpdates(expectedRevision: Long?): HerServiceAuthorization {
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val futures = listOf("Sykmelding", "Legemelding").map { service ->
                executor.submit(
                    Callable {
                        check(start.await(10, TimeUnit.SECONDS))
                        try {
                            repository.replace(herId, setOf(service), expectedRevision, "operator-$service")
                        } catch (_: HerServiceAuthorizationConflictException) {
                            null
                        }
                    }
                )
            }
            start.countDown()
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == null })
            return results.filterNotNull().single()
        } finally {
            executor.shutdownNow()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }
}
