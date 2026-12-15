package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CachedOAuthStoreTest {
    private val redirect = "http://127.0.0.1:9999/cb"
    private val verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ12"
    private val now = System.currentTimeMillis()

    private fun challenge(v: String) = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.US_ASCII)))

    private class MemStorage : BlobStorage {
        @Volatile var blob: String? = null
        @Volatile var lockdown = false
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        val lockdownWrites = AtomicInteger()
        @Volatile var failWrites = false
        @Volatile var failClear = false
        @Volatile var failLockdown = false
        override fun read(): String? { reads.incrementAndGet(); return blob }
        override fun write(blob: String): Boolean {
            if (failWrites) return false
            writes.incrementAndGet()
            this.blob = blob
            return true
        }
        override fun clear(): Boolean {
            if (failClear) return false
            this.blob = null
            return true
        }
        override fun isLockedDown(): Boolean = lockdown
        override fun setLockdown(locked: Boolean): Boolean {
            if (failLockdown) return false
            lockdownWrites.incrementAndGet()
            this.lockdown = locked
            return true
        }
    }

    private fun pair(store: OAuthPort): Triple<RegisterOutcome.Success, String, String> {
        val c = store.registerClient("c", listOf(redirect), null, now) as RegisterOutcome.Success
        val code = (store.createAuthorizationCode(c.client.clientId, redirect, "phone:read", challenge(verifier), now) as CreateCodeOutcome.Success).code
        val t = store.exchangeAuthorizationCode(code, c.client.clientId, redirect, verifier, c.clientSecret, now) as TokenOutcome.Success
        return Triple(c, t.accessToken, t.refreshToken)
    }

    @Test fun parsesTheBlobOnceAndServesReadsFromMemory() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (_, access, _) = pair(store)
        repeat(500) { assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Valid) }
        store.listClients(); store.clientCount()
        assertEquals("one read at first use", 1, storage.reads.get())
    }

    @Test fun stateSurvivesAReloadFromStorage() {
        val storage = MemStorage()
        val first = CachedOAuthStore(storage) { now }
        val (c, access, refresh) = pair(first)
        val second = CachedOAuthStore(storage) { now } // new process
        assertTrue(second.validateAccessToken(access, now) is AccessOutcome.Valid)
        assertEquals(1, second.clientCount())
        // rotation is persisted, and reuse of the old token after the reload is detected
        val rotated = second.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now) as TokenOutcome.Success
        val third = CachedOAuthStore(storage) { now }
        val reuse = third.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now)
        assertTrue(reuse is TokenOutcome.Failure)
        assertTrue(third.validateAccessToken(rotated.accessToken, now) is AccessOutcome.Invalid)
    }

    @Test fun replayedCodeRevokesTheFamilyAndStaysRevokedAcrossReload() {
        val storage = MemStorage()
        val first = CachedOAuthStore(storage) { now }
        val c = first.registerClient("c", listOf(redirect), null, now) as RegisterOutcome.Success
        val code = (first.createAuthorizationCode(c.client.clientId, redirect, "phone:read", challenge(verifier), now) as CreateCodeOutcome.Success).code
        val t = first.exchangeAuthorizationCode(code, c.client.clientId, redirect, verifier, c.clientSecret, now) as TokenOutcome.Success

        val later = now + OAuthStore.CODE_TTL_MS + 1_000 // the plain code entry is long gone
        val second = CachedOAuthStore(storage) { later } // new process: state comes from the blob
        assertTrue(second.validateAccessToken(t.accessToken, later) is AccessOutcome.Valid)
        val replay = second.exchangeAuthorizationCode(code, c.client.clientId, redirect, verifier, c.clientSecret, later)
        assertEquals("invalid_grant", (replay as TokenOutcome.Failure).error)
        assertTrue(second.validateAccessToken(t.accessToken, later) is AccessOutcome.Invalid)

        val third = CachedOAuthStore(storage) { later }
        assertTrue(third.validateAccessToken(t.accessToken, later) is AccessOutcome.Invalid)
        assertTrue(third.rotateRefreshToken(t.refreshToken, c.client.clientId, c.clientSecret, later) is TokenOutcome.Failure)
    }
    @Test fun sixteenThreadsLoseNothingAndNeverThrow() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val seed = pair(store)
        val shared = seed.third
        val pool = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        val done = CountDownLatch(16)
        val errors = AtomicInteger(); val registered = AtomicInteger(); val rotated = AtomicInteger()
        for (i in 0 until 16) pool.execute {
            try {
                start.await()
                for (j in 0 until 20) when ((i + j) % 3) {
                    0 -> if (store.registerClient("t$i-$j", listOf(redirect), null, now) is RegisterOutcome.Success) registered.incrementAndGet()
                    1 -> if (store.rotateRefreshToken(shared, seed.first.client.clientId, seed.first.clientSecret, now) is TokenOutcome.Success) rotated.incrementAndGet()
                    else -> { store.clientCount(); store.validateAccessToken(seed.second, now) }
                }
            } catch (e: Throwable) { errors.incrementAndGet() } finally { done.countDown() }
        }
        start.countDown()
        assertTrue(done.await(60, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(0, errors.get())
        assertEquals("exactly one rotation of a shared token may win", 1, rotated.get())
        assertEquals(1 + registered.get(), store.clientCount())
        // the persisted copy equals the in-memory state
        assertEquals(store.clientCount(), CachedOAuthStore(storage) { now }.clientCount())
    }

    @Test fun revokeAllIsPersistedAndImmediate() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (_, access, _) = pair(store)
        store.revokeAll()
        assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Invalid)
        assertEquals(0, CachedOAuthStore(storage) { now }.clientCount())
    }

    @Test fun aFailedWriteDropsTheCacheSoDiskIsTheTruth() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (c, access, _) = pair(store)
        storage.failWrites = true
        val extra = store.registerClient("lost", listOf(redirect), null, now)
        assertTrue(extra is RegisterOutcome.Success)
        // The registration was never persisted, so after the failure the store shows only what is on disk.
        assertEquals(1, store.clientCount())
        assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Valid)
        assertEquals(c.client.clientId, store.listClients().single().clientId)
    }

    @Test fun readsDoNotWrite() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (_, access, _) = pair(store)
        val writes = storage.writes.get()
        repeat(50) { store.validateAccessToken(access, now); store.listClients() }
        assertEquals(writes, storage.writes.get())
    }

    // ---- DCR clean-up ----

    @Test fun clientsThatNeverAuthorizedAreRemovedAfterFifteenMinutes() {
        val s = OAuthStore()
        val idle = s.registerClient("idle", listOf(redirect), null, 1_000L) as RegisterOutcome.Success
        val active = s.registerClient("active", listOf(redirect), null, 1_000L) as RegisterOutcome.Success
        val code = (s.createAuthorizationCode(active.client.clientId, redirect, "phone:read", challenge(verifier), 2_000L) as CreateCodeOutcome.Success).code
        assertTrue(s.exchangeAuthorizationCode(code, active.client.clientId, redirect, verifier, active.clientSecret, 3_000L) is TokenOutcome.Success)

        val fifteen = OAuthStore.UNACTIVATED_CLIENT_TTL_MS
        assertEquals(15 * 60 * 1000L, fifteen)
        s.pruneForStorage(1_000L + fifteen - 1)
        assertEquals(2, s.clientCount())
        s.pruneForStorage(1_000L + fifteen)
        assertEquals(listOf(active.client.clientId), s.listClients().map { it.clientId })
        assertFalse(s.listClients().any { it.clientId == idle.client.clientId })
    }

    @Test fun pruningFreesRegistrationSlotsAtTheCap() {
        val s = OAuthStore()
        repeat(OAuthStore.MAX_CLIENTS) { assertTrue(s.registerClient("c$it", listOf(redirect), null, 1_000L) is RegisterOutcome.Success) }
        assertTrue(s.registerClient("full", listOf(redirect), null, 2_000L) is RegisterOutcome.Failure)
        val later = 1_000L + OAuthStore.UNACTIVATED_CLIENT_TTL_MS
        assertTrue(s.registerClient("after-cleanup", listOf(redirect), null, later) is RegisterOutcome.Success)
    }

    @Test fun activationSurvivesSerialization() {
        val s = OAuthStore()
        val c = s.registerClient("c", listOf(redirect), null, 1_000L) as RegisterOutcome.Success
        val restored = OAuthStore.deserialize(s.serialize())
        assertFalse(restored.listClients().single().activated)
        val code = (restored.createAuthorizationCode(c.client.clientId, redirect, "phone:read", challenge(verifier), 2_000L) as CreateCodeOutcome.Success).code
        restored.exchangeAuthorizationCode(code, c.client.clientId, redirect, verifier, c.clientSecret, 3_000L)
        assertTrue(OAuthStore.deserialize(restored.serialize()).listClients().single().activated)
        // stores written before this field existed load as activated (nothing is deleted on upgrade)
        val legacy = """{"clients":[{"client_id":"x","client_name":"n","redirect_uris":["$redirect"],"scope":"phone:read","created_at_ms":1}],"tokens":[],"codes":[]}"""
        assertTrue(OAuthStore.deserialize(legacy).listClients().single().activated)
    }

    @Test fun failedWriteDuringRevokeLocksDownAndNeverRestoresToken() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (c, access, refresh) = pair(store)
        storage.failWrites = true
        assertTrue(store.revokeToken(refresh, c.client.clientId, c.clientSecret))
        assertTrue(store.isLockedDown())
        assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Invalid)
        assertTrue(store.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now) is TokenOutcome.Failure)
    }

    @Test fun failedClearDuringRevokeAllLocksDownAndNeverRestoresClients() {
        val failingClear = object : BlobStorage {
            var blob: String? = null
            override fun read(): String? = blob
            override fun write(blob: String): Boolean {
                this.blob = blob
                return true
            }
            override fun clear(): Boolean = false
        }
        val store = CachedOAuthStore(failingClear) { now }
        val (_, access, _) = pair(store)
        store.revokeAll()
        assertTrue(store.isLockedDown())
        assertEquals(0, store.clientCount())
        assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Invalid)
    }

    @Test fun revokedRefreshTokensAreCappedForStorage() {
        val s = OAuthStore()
        val c = s.registerClient("cap", listOf(redirect), null, now) as RegisterOutcome.Success
        val total = OAuthStore.MAX_REVOKED_REFRESH + 40
        repeat(total) {
            val code = (s.createAuthorizationCode(c.client.clientId, redirect, "phone:read", challenge(verifier), now) as CreateCodeOutcome.Success).code
            val tok = s.exchangeAuthorizationCode(code, c.client.clientId, redirect, verifier, c.clientSecret, now) as TokenOutcome.Success
            assertTrue(s.revokeToken(tok.refreshToken!!, c.client.clientId, c.clientSecret))
        }
        s.pruneForStorage(now)
        val root = org.json.JSONObject(s.serialize())
        val tokens = root.getJSONArray("tokens")
        var revokedRefresh = 0
        for (i in 0 until tokens.length()) {
            val t = tokens.getJSONObject(i)
            if (t.getString("kind") == "refresh" && t.getBoolean("revoked")) revokedRefresh++
        }
        assertTrue("expected <= ${OAuthStore.MAX_REVOKED_REFRESH}, got $revokedRefresh", revokedRefresh <= OAuthStore.MAX_REVOKED_REFRESH)
    }

    @Test fun failedRevokePersistStaysLockedAcrossRestartUntilRevokeAllSucceeds() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (c, access, refresh) = pair(store)
        assertEquals("normal operation writes no lockdown marker", 0, storage.lockdownWrites.get())

        storage.failWrites = true
        assertTrue(store.revokeToken(refresh, c.client.clientId, c.clientSecret))
        assertTrue(store.isLockedDown())
        assertTrue(storage.lockdown)

        // Simulated process restart with disk writes restored: store still starts locked down.
        storage.failWrites = false
        val restarted = CachedOAuthStore(storage) { now }
        assertTrue(restarted.isLockedDown())
        assertTrue(restarted.validateAccessToken(access, now) is AccessOutcome.Invalid)
        assertTrue(restarted.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now) is TokenOutcome.Failure)
        assertEquals(0, restarted.clientCount())
        assertTrue(restarted.listClients().isEmpty())

        // Successful revokeAll clears the durable lockdown marker and restores normal operation.
        restarted.revokeAll()
        assertFalse(restarted.isLockedDown())
        assertFalse(storage.lockdown)
        val afterReset = CachedOAuthStore(storage) { now }
        assertFalse(afterReset.isLockedDown())
        val (_, freshAccess, _) = pair(afterReset)
        assertTrue(afterReset.validateAccessToken(freshAccess, now) is AccessOutcome.Valid)
    }

    @Test fun failedLockdownMarkerWriteClearsStoredBlobAsLastResort() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (c, access, refresh) = pair(store)
        assertNotNull(storage.blob)

        storage.failWrites = true
        storage.failLockdown = true
        assertTrue(store.revokeToken(refresh, c.client.clientId, c.clientSecret))
        assertTrue(store.isLockedDown())
        assertNull("stored OAuth blob must be cleared as last resort", storage.blob)

        storage.failWrites = false
        storage.failLockdown = false
        val restarted = CachedOAuthStore(storage) { now }
        assertTrue(restarted.validateAccessToken(access, now) is AccessOutcome.Invalid)
        assertEquals(0, restarted.clientCount())
    }

    @Test fun normalOperationAndNormalRevokeAllWriteNoLockdownMarker() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (c, _, refresh) = pair(store)
        assertTrue(store.revokeToken(refresh, c.client.clientId, c.clientSecret))
        store.revokeAll()
        assertEquals(0, storage.lockdownWrites.get())
        assertFalse(storage.lockdown)
    }

    @Test fun successfulRotationWithWriteFailureLocksDownAndRefusesOldRefreshAfterRestart() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val (c, access, refresh) = pair(store)

        storage.failWrites = true
        store.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now)
        assertTrue(store.isLockedDown())
        assertTrue(storage.lockdown)
        assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Invalid)

        storage.failWrites = false
        val restarted = CachedOAuthStore(storage) { now }
        assertTrue(restarted.isLockedDown())
        val replay = restarted.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now)
        assertTrue(replay is TokenOutcome.Failure)
        assertTrue(restarted.validateAccessToken(access, now) is AccessOutcome.Invalid)
    }

    @Test fun successfulExchangeWithWriteFailureLocksDownAndRefusesCodeReuseAfterRestart() {
        val storage = MemStorage()
        val store = CachedOAuthStore(storage) { now }
        val c = store.registerClient("c", listOf(redirect), null, now) as RegisterOutcome.Success
        val code = (store.createAuthorizationCode(c.client.clientId, redirect, "phone:read", challenge(verifier), now) as CreateCodeOutcome.Success).code

        storage.failWrites = true
        store.exchangeAuthorizationCode(code, c.client.clientId, redirect, verifier, c.clientSecret, now)
        assertTrue(store.isLockedDown())
        assertTrue(storage.lockdown)

        storage.failWrites = false
        val restarted = CachedOAuthStore(storage) { now }
        assertTrue(restarted.isLockedDown())
        val reuse = restarted.exchangeAuthorizationCode(code, c.client.clientId, redirect, verifier, c.clientSecret, now)
        assertTrue(reuse is TokenOutcome.Failure)
    }

    @Test fun failedMarkerWriteAndClearStaysLockedInProcessRefusesRevokeConfirmAndLocksDurablyOnRecovery() {
        val storage = MemStorage()
        val failures = mutableListOf<String>()
        val store = CachedOAuthStore(storage, onLockdownFailure = { failures.add(it) }) { now }
        val (c, access, refresh) = pair(store)

        storage.failWrites = true
        storage.failLockdown = true
        storage.failClear = true
        val revoked = store.revokeToken(refresh, c.client.clientId, c.clientSecret)
        assertFalse("revoke must return false when durable state cannot be established", revoked)
        assertTrue(store.isLockedDown())
        assertFalse(storage.lockdown)
        assertNotNull(storage.blob)
        assertEquals(listOf("lockdown_marker_write_failed", "lockdown_blob_clear_failed"), failures)

        // Remains locked in-process while marker persistence is still failing.
        assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Invalid)
        assertTrue(store.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now) is TokenOutcome.Failure)
        assertEquals(0, store.clientCount())
        assertTrue(failures.contains("lockdown_marker_retry_failed"))
        assertTrue(failures.all { it.startsWith("lockdown_") })

        // Once storage recovers, the next operation persists the lockdown marker durably.
        storage.failLockdown = false
        storage.failClear = false
        storage.failWrites = false
        assertTrue(store.validateAccessToken(access, now) is AccessOutcome.Invalid)
        assertTrue("lockdown marker must be persisted once storage recovers", storage.lockdown)

        val restarted = CachedOAuthStore(storage) { now }
        assertTrue(restarted.isLockedDown())
        assertTrue(restarted.validateAccessToken(access, now) is AccessOutcome.Invalid)
        assertTrue(restarted.rotateRefreshToken(refresh, c.client.clientId, c.clientSecret, now) is TokenOutcome.Failure)
    }
}
