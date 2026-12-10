package no.nav.emottak.ebms.async.processing

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class MessageProcessingLocks {
    private class Entry(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val entries = mutableMapOf<List<String>, Entry>()

    suspend fun <T> withLock(identity: List<String>, block: suspend () -> T): T {
        val entry = synchronized(entries) {
            entries.getOrPut(identity) { Entry() }.also { it.users++ }
        }
        try {
            return entry.mutex.withLock { block() }
        } finally {
            synchronized(entries) {
                if (--entry.users == 0) entries.remove(identity)
            }
        }
    }
}
