package dev.flexaccess.ezvpn

import dev.flexaccess.ezvpn.tunnelcore.SecretKeyCheck
import dev.flexaccess.ezvpn.tunnelcore.SecretKeyRefusal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The key list over a stand-in secret store and key check: what a refused
 * record, a failed check and an unreadable list each do to what is stored.
 * The linked core's own answers are ScreensE2eTest's.
 */
class AuthKeyStoreTest {
    private class MemoryStore(var failReads: Boolean = false) : SecretStore {
        val values = HashMap<String, String>()
        var writes = 0

        override fun get(key: String): String? {
            if (failReads) throw SecretStoreException("couldn't decrypt secret \"$key\"")
            return values[key]
        }

        override fun put(key: String, value: String) {
            writes++
            values[key] = value
        }

        override fun remove(key: String) {
            writes++
            values.remove(key)
        }
    }

    /** A stand-in for the core: "good-…" is a key, "typo-…" is refused, "fault-…" fails the check. */
    private val check: (String) -> SecretKeyCheck = { secret ->
        when {
            secret.startsWith("good-") -> SecretKeyCheck.Valid("id-of-$secret")
            secret.startsWith("typo-") -> SecretKeyCheck.Refused(SecretKeyRefusal.MISTYPED)
            secret.startsWith("fault-") -> SecretKeyCheck.Failed("the key library failed")
            else -> SecretKeyCheck.Refused(SecretKeyRefusal.MALFORMED)
        }
    }

    private fun seeded(vararg secrets: String): MemoryStore {
        val store = MemoryStore()
        val array = JSONArray()
        secrets.forEachIndexed { index, secret ->
            array.put(JSONObject().put("id", "id$index").put("name", "key $index").put("secret", secret))
        }
        store.values["auth-keys"] = array.toString()
        return store
    }

    private fun storedSecrets(store: MemoryStore): List<String> {
        val array = JSONArray(store.values.getValue("auth-keys"))
        return (0 until array.length()).map { array.getJSONObject(it).getString("secret") }
    }

    @Test fun addSaysWhetherARefusedSecretWasMistyped() {
        val keys = AuthKeyStore(MemoryStore(), check)
        assertEquals(SecretKeyRefusal.MISTYPED.message, keys.add("a", "typo-1").exceptionOrNull()?.message)
        assertEquals(SecretKeyRefusal.MALFORMED.message, keys.add("a", "nope").exceptionOrNull()?.message)
        // A check that failed says nothing about the secret: not called invalid.
        assertEquals("The key could not be checked: the key library failed.", keys.add("a", "fault-1").exceptionOrNull()?.message)
        assertTrue(keys.keys.value.isEmpty())
        assertEquals("id-of-good-1", keys.add("a", " good-1 ").getOrThrow().publicKeyId)
    }

    /** A refused record is no key: left out, and gone from the store at the next write. */
    @Test fun aRefusedRecordIsLeftOutAndGoneAtTheNextWrite() {
        val store = seeded("good-1", "typo-2")
        val keys = AuthKeyStore(store, check)
        assertNull(keys.unread.value)
        assertEquals(listOf("good-1"), keys.keys.value.map { it.secret })
        assertEquals(0, store.writes)
        assertNull(keys.rename("id0", "renamed"))
        assertEquals(listOf("good-1"), storedSecrets(store))
    }

    /** A failed check is no refusal: the key stays stored, and no write goes over the list. */
    @Test fun aFailedCheckLeavesTheStoredListAlone() {
        val store = seeded("good-1", "fault-2")
        val keys = AuthKeyStore(store, check)
        val unread = AuthKeyStore.Unread.Check("the key library failed")
        assertEquals(unread, keys.unread.value)
        assertEquals(listOf("good-1"), keys.keys.value.map { it.secret })

        assertEquals(unread.message, keys.add("new", "good-3").exceptionOrNull()?.message)
        assertEquals(unread.message, keys.rename("id0", "renamed"))
        assertEquals(unread.message, keys.delete("id0"))
        assertNull("only an undecodable list is reset", keys.reset())
        assertEquals(unread, keys.unread.value)
        assertEquals(0, store.writes)
        assertEquals(listOf("good-1", "fault-2"), storedSecrets(store))
        assertEquals(listOf("key 0"), keys.keys.value.map { it.name })
    }

    @Test fun aListTheStoreDidNotHandOverIsNotAnEmptyList() {
        val store = seeded("good-1")
        store.failReads = true
        val keys = AuthKeyStore(store, check)
        assertTrue(keys.unread.value is AuthKeyStore.Unread.Store)
        assertNotNull(keys.add("new", "good-3").exceptionOrNull())
        assertNull(keys.reset())
        assertEquals(0, store.writes)
        assertEquals(listOf("good-1"), storedSecrets(store))
    }

    /** Not a key list and never will be: unread, not empty, until it is reset. */
    @Test fun anUndecodableListIsUnreadUntilItIsReset() {
        val store = MemoryStore()
        store.values["auth-keys"] = "not a key list"
        val keys = AuthKeyStore(store, check)
        assertEquals(AuthKeyStore.Unread.Undecodable, keys.unread.value)
        assertNotNull(keys.add("new", "good-3").exceptionOrNull())
        assertEquals("not a key list", store.values["auth-keys"])

        assertNull(keys.reset())
        assertNull(keys.unread.value)
        keys.add("new", "good-3").getOrThrow()
        assertEquals(listOf("good-3"), storedSecrets(store))
    }
}
