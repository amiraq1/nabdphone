package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class DaemonClientCountCacheTest {

    @Test
    fun cachesHitsAndInvalidatesOnMtimeSizeDeleteAndExplicitInvalidate() {
        val dir = createTempDirectory("nabd-cache-test").toFile()
        try {
            val file = File(dir, "daemon-oauth.json")
            var parseCalls = 0
            val cache = DaemonClientCache { f ->
                parseCalls++
                DaemonOAuthState.readClientsFromFile(f)
            }

            // Missing file -> 0 without caching stale entries
            assertEquals(0, cache.getClientCount(file))
            assertEquals(0, parseCalls)

            // Write 1 client -> parses once, then hits cache
            file.writeText(
                """{"version":1,"revoked_epoch":0,"clients":{"c1":{"client_id":"c1","name":"A","redirect_uris":["https://a/cb"],"scope":"phone:read","created_at_ms":1,"activated":true,"token_endpoint_auth_method":"none"}}}"""
            )
            file.setLastModified(1_700_000_001_000L)
            assertEquals(1, cache.getClientCount(file))
            assertEquals(1, cache.getClientCount(file))
            assertEquals(1, parseCalls)

            // Explicit invalidate forces re-parse
            cache.invalidate()
            assertEquals(1, cache.getClientCount(file))
            assertEquals(2, parseCalls)

            // File modification (mtime/size change) invalidates cache
            file.writeText(
                """{"version":1,"revoked_epoch":0,"clients":{"c1":{"client_id":"c1","name":"A","redirect_uris":["https://a/cb"],"scope":"phone:read","created_at_ms":1,"activated":true,"token_endpoint_auth_method":"none"},"c2":{"client_id":"c2","name":"B","redirect_uris":["https://b/cb"],"scope":"phone:read","created_at_ms":2,"activated":true,"token_endpoint_auth_method":"none"}}}"""
            )
            file.setLastModified(1_700_000_002_000L)
            assertEquals(2, cache.getClientCount(file))
            assertEquals(3, parseCalls)

            // File deletion fails closed to 0
            file.delete()
            assertEquals(0, cache.getClientCount(file))
        } finally {
            dir.deleteRecursively()
        }
    }
}
