/*
 *  Copyright 2024 LY Corporation
 *
 *  LY Corporation licenses this file to you under the Apache License,
 *  version 2.0 (the "License"); you may not use this file except in compliance
 *  with the License. You may obtain a copy of the License at:
 *
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *  WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *  License for the specific language governing permissions and limitations
 *  under the License.
 */

package com.linecorp.cse.reqshield

import com.linecorp.cse.reqshield.support.config.LocalLockLimit
import com.linecorp.cse.reqshield.support.constant.ConfigValues.LOCK_KEY_PREFIX
import com.linecorp.cse.reqshield.support.constant.ConfigValues.LOCK_MONITOR_INTERVAL_MILLIS
import com.linecorp.cse.reqshield.support.constant.ConfigValues.UNLIMITED_LOCK_ENTRIES
import com.linecorp.cse.reqshield.support.utils.nextLocalLockToken
import com.linecorp.cse.reqshield.support.utils.nowToEpochTime
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val log = LoggerFactory.getLogger(KeyLocalLock::class.java)

class KeyLocalLock(private val lockTimeoutMillis: Long) : KeyLock {
    /**
     * A text in front of each key of this lock. The lock map is shared in the JVM by key, so a lock that guards
     * something inside one ReqShield instance sets this to keep its entries apart from those of other instances.
     * The default is not empty: with an empty text, a cache key that starts with the scope of an instance would
     * reach the entries of that instance. No scope may be the start of another one.
     */
    private var keyScope: String = "local:"

    internal constructor(lockTimeoutMillis: Long, keyScope: String) : this(lockTimeoutMillis) {
        this.keyScope = keyScope
    }

    /**
     * Internal lock state holder.
     * Using class instead of data class to allow mutable expiresAt for atomic updates.
     */
    private class LockInfo(
        val semaphore: Semaphore,
        /**
         * Expiration timestamp in milliseconds.
         * @Volatile ensures visibility across threads when updated inside compute() and read by monitor.
         */
        @Volatile var expiresAt: Long,
        /**
         * Tracks whether the lock is currently held.
         * Uses AtomicBoolean with CAS operations to prevent over-release
         * when multiple threads race to release the same lock (e.g., tryLock expiration
         * check vs unLock, or monitor cleanup vs unLock).
         */
        val isHeld: AtomicBoolean = AtomicBoolean(false),
        /**
         * Ownership token of the current holder.
         * Only the holder presenting this token may release the lock, which keeps a holder
         * whose lock expired from releasing the lock of the holder that took it over.
         * It is null only while the entry is being built inside compute(): unLock and the monitor
         * drop the whole entry instead of clearing the token, so every entry in the map is held.
         * @Volatile ensures visibility across threads when updated inside compute() and read by monitor.
         */
        @Volatile var token: String? = null,
    )

    companion object {
        // Global lockMap shared by all instances - CRITICAL FIX for request collapsing
        // An entry lives only while its lock is held, so the map is almost empty. With the default 16 bins, locks of
        // different keys would contend for the same bins.
        private val lockMap = ConcurrentHashMap<String, LockInfo>(LOCK_MAP_INITIAL_CAPACITY)

        private const val LOCK_MAP_INITIAL_CAPACITY = 1024

        // Single scheduler shared by all instances
        @Volatile
        private var sharedScheduler: ScheduledExecutorService? = null

        private fun nextToken(): String = nextLocalLockToken()

        // Thread-safe lazy initialization
        private fun getOrCreateScheduler(): ScheduledExecutorService {
            return sharedScheduler ?: synchronized(this) {
                sharedScheduler ?: createScheduler().also {
                    sharedScheduler = it
                    startMonitoring(it)
                }
            }
        }

        private fun createScheduler(): ScheduledExecutorService {
            return Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "req-shield-lock-monitor").apply {
                    isDaemon = true // Does not prevent JVM shutdown
                    priority = Thread.MIN_PRIORITY // Low priority
                }
            }
        }

        private fun startMonitoring(scheduler: ScheduledExecutorService) {
            // Single cleanup task operating on the global lockMap
            scheduler.scheduleWithFixedDelay({
                try {
                    val now = System.currentTimeMillis()
                    val before = lockMap.size
                    // Remove expired locks using compute() for atomic check-and-remove.
                    // This prevents TOCTOU race condition where removeIf's lambda returns true
                    // but the actual removal happens after a new lock is acquired.
                    // compute() guarantees atomic execution per key, so cleanup and tryLock
                    // are mutually exclusive for the same key.
                    lockMap.keys.forEach { key ->
                        lockMap.compute(key) { _, lockInfo ->
                            if (lockInfo == null) return@compute null

                            if (now > lockInfo.expiresAt) {
                                // Expired lock: force release regardless of isHeld state.
                                // This handles the case where unlock() was missed due to exception.
                                // CAS ensures safe release (no-op if already released).
                                if (lockInfo.isHeld.compareAndSet(true, false)) {
                                    lockInfo.token = null
                                    lockInfo.semaphore.release()
                                }
                                null // Atomic removal
                            } else {
                                lockInfo // Keep the entry
                            }
                        }
                    }
                    val after = lockMap.size
                    if (log.isTraceEnabled && before > after) {
                        log.trace("Cleaned up {} expired locks, {} remaining", before - after, after)
                    }
                } catch (e: Exception) {
                    log.error("Error in shared lock lifecycle monitoring: {}", e.message, e)
                }
            }, 0, LOCK_MONITOR_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)
        }

        // Automatic cleanup on JVM shutdown
        init {
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    sharedScheduler?.let { scheduler ->
                        log.debug("Shutting down shared ReqShield scheduler")
                        scheduler.shutdown()
                        try {
                            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                                scheduler.shutdownNow()
                            }
                        } catch (_: InterruptedException) {
                            scheduler.shutdownNow()
                        }
                    }
                }.apply { name = "req-shield-shutdown-hook" },
            )
        }
    }

    init {
        // Initialize scheduler on first instance creation
        getOrCreateScheduler()
    }

    // Internal cleanup method no longer needed per-instance with single shared cleanup

    override fun tryLock(
        key: String,
        lockType: LockType,
    ): String? {
        val completeKey = buildLockKey(key, lockType)
        val now = nowToEpochTime()
        // An entry exists only while its lock is held, so an entry that has not expired means the lock is taken.
        // A failed attempt changes nothing, so it needs no lock on the map bin. Only an attempt that can get the lock
        // goes on to compute(): a new key, or an entry that expired.
        lockMap[completeKey]?.let { if (now <= it.expiresAt) return null }
        val acquiredToken = AtomicReference<String?>(null)

        // Use compute() for atomic lock acquisition.
        // This ensures mutual exclusion with cleanup - they cannot race on the same key.
        lockMap.compute(completeKey) { _, existing ->
            if (existing != null) {
                // Force-release expired locks to allow reacquisition.
                // Use CAS to prevent race condition with concurrent unLock().
                // Without CAS, if unLock() executes between isHeld.get() and release(),
                // both threads would call release(), causing over-release (permits > 1).
                if (now > existing.expiresAt && existing.isHeld.compareAndSet(true, false)) {
                    // Clear the token so the previous holder can no longer release this lock
                    existing.token = null
                    existing.semaphore.release()
                }

                // Existing entry: try to acquire semaphore
                if (existing.semaphore.tryAcquire()) {
                    val token = nextToken()
                    existing.isHeld.set(true)
                    existing.token = token
                    existing.expiresAt = now + lockTimeoutMillis
                    acquiredToken.set(token)
                }
                existing
            } else {
                // At the cap, hand out a permit that no map entry backs instead of refusing.
                // The caller then takes its normal path and writes the cache; making it wait
                // would stall it on a holder that does not exist. Only this key's collapsing
                // is lost, and the later unLock simply finds nothing to release.
                // mappingCount() adds up the counter cells of the map, so it is read only while a cap is set
                if (LocalLockLimit.maxEntries != UNLIMITED_LOCK_ENTRIES &&
                    LocalLockLimit.rejectsNewEntry(lockMap.mappingCount())
                ) {
                    acquiredToken.set(nextToken())
                    return@compute null
                }

                // New entry: create and acquire
                val token = nextToken()
                val newLock = LockInfo(Semaphore(1), now + lockTimeoutMillis)
                newLock.semaphore.tryAcquire() // Always succeeds for new semaphore
                newLock.isHeld.set(true)
                newLock.token = token
                acquiredToken.set(token)
                newLock
            }
        }
        return acquiredToken.get()
    }

    override fun unLock(
        key: String,
        lockType: LockType,
        token: String,
    ): Boolean {
        val completeKey = buildLockKey(key, lockType)
        val released = AtomicBoolean(false)

        // Release inside compute() so that the ownership check, the release and the removal are
        // atomic with respect to tryLock() and the monitor cleanup. Reading the token outside
        // compute() would allow "read token == mine -> lock expires and is reacquired by someone
        // else -> release" and would therefore release the new owner's lock.
        lockMap.compute(completeKey) { _, existing ->
            if (existing == null) return@compute null

            if (existing.token == token && existing.isHeld.compareAndSet(true, false)) {
                existing.semaphore.release()
                released.set(true)
                // Drop the entry immediately rather than leaving it for the monitor. No reference
                // to it escapes this lambda, and the next tryLock() just creates a fresh one, so
                // keeping it would only pin the key until its lockTimeoutMillis runs out.
                return@compute null
            }
            existing
        }

        if (!released.get()) {
            log.debug("Attempted to unlock key '{}' that is not held or is owned by another holder", completeKey)
        }
        return released.get()
    }

    private fun buildLockKey(
        key: String,
        lockType: LockType,
    ): String = "$LOCK_KEY_PREFIX$keyScope${key}_${lockType.name}"

    fun shutdown() {
        // Shared scheduler is managed globally, no individual shutdown needed
        log.debug("KeyLocalLock instance shutdown (scheduler managed globally)")
    }
}
