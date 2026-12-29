package com.netmusiclite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineMigrationTest {
    @Test fun importsCredentialsAndKeepsSerializedAccountList() {
        val accounts = "[{\"u\":\"old-token\",\"id\":7,\"c\":\"csrf\"}]"
        val imported = legacySessionImport(mapOf("music_u" to "old-token", "csrf" to "csrf", "uid" to 7L, "accounts" to accounts), emptyMap<String, Any>())
        assertEquals("old-token", imported["auth_token"])
        assertEquals("csrf", imported["token_hint"])
        assertEquals(7L, imported["uid"])
        assertEquals(accounts, imported["accounts"])
        assertEquals(true, imported["legacy_imported"])
        assertFalse(imported.containsKey("music_u"))
    }

    @Test fun upgradeDoesNotOverwriteCurrentAccount() {
        val imported = legacySessionImport(mapOf("music_u" to "old", "uid" to 1L, "csrf" to "old-hint"), mapOf("auth_token" to "new", "uid" to 2L))
        assertFalse(imported.containsKey("auth_token"))
        assertFalse(imported.containsKey("uid"))
        assertFalse(imported.containsKey("token_hint"))
    }

    @Test fun clearedOrLoggedOutSessionDoesNotResurrectOldAccount() {
        assertTrue(legacySessionImport(mapOf("music_u" to "old"), mapOf("legacy_imported" to true)).isEmpty())
        assertFalse(legacySessionImport(mapOf("music_u" to "old"), mapOf("uid" to 0L)).containsKey("auth_token"))
        assertFalse(legacySessionImport(mapOf("music_u" to "old"), mapOf("guest_mode" to true)).containsKey("auth_token"))
    }

    @Test fun searchesUseOffsetAndTotalWhenHasMoreIsAbsent() {
        assertTrue(searchHasMore(null, total = 45, offset = 20, count = 20, limit = 20))
        assertFalse(searchHasMore(null, total = 45, offset = 40, count = 5, limit = 20))
    }

    @Test fun unreliableFalseDoesNotHideLaterPagesAndEmptyPagesStop() {
        assertTrue(searchHasMore(false, total = 200, offset = 0, count = 20, limit = 20))
        assertFalse(searchHasMore(false, total = 40, offset = 20, count = 20, limit = 20))
        assertFalse(searchHasMore(true, total = 200, offset = 20, count = 0, limit = 20))
        assertTrue(searchHasMore(null, total = 0, offset = 0, count = 20, limit = 20))
        assertFalse(searchHasMore(null, total = 0, offset = 20, count = 3, limit = 20))
    }

    @Test fun unavailablePrivilegeIsDistinctFromUnknownAndVipPlayable() {
        assertNull(songAvailability(null, null))
        assertNull(songAvailability(0, null))
        assertEquals(false, songAvailability(-1, 320000))
        assertEquals(false, songAvailability(0, 0))
        assertEquals(true, songAvailability(0, 320000))
    }
}
