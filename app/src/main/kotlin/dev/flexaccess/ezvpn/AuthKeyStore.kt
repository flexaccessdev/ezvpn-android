package dev.flexaccess.ezvpn

import dev.flexaccess.ezvpn.tunnelcore.NameResult
import dev.flexaccess.ezvpn.tunnelcore.SecretKeyCheck
import dev.flexaccess.ezvpn.tunnelcore.TunnelNameError
import dev.flexaccess.ezvpn.tunnelcore.TunnelNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

/**
 * The app's shared, named client auth keys — the same model the desktop and
 * Apple apps use: one list of keypairs that profiles reference by id, so
 * several profiles can authenticate with one device identity instead of
 * pasting the same secret into each.
 *
 * The whole list persists as one JSON document in the [SecretStore] (names
 * ride along with the secrets; public key IDs are never stored — each
 * is re-derived via the FFI on load, by [check]). A stored secret the core
 * refuses is not a key: it is left out, and gone from the store at the next
 * write, as is a list entry that is no record at all (the app writes none).
 * A check that failed is no refusal: its record is left out of the
 * view and the list is left as stored, with every write refused, and so is a
 * list that could not be read or decoded. The tunnel never reads this list: saving a
 * profile copies the selected key's secret into that profile's own secret, which
 * is what the service resolves (see [ProfileStore]).
 */
class AuthKeyStore(private val secrets: SecretStore, private val check: (String) -> SecretKeyCheck = AuthKey::check) {
    /**
     * One named keypair. `publicKeyId`, its `mldsa87-id:` public key ID,
     * is derived, not persisted: it is what the screens show for the key, what
     * goes in the server's authorized_clients file, and how the server's log
     * names a refused key.
     */
    data class Key(val id: String, val name: String, val secret: String, val publicKeyId: String)

    private val _keys = MutableStateFlow<List<Key>>(emptyList())
    val keys: StateFlow<List<Key>> = _keys.asStateFlow()

    /** Why [keys] is not the whole stored list. */
    sealed interface Unread {
        val message: String

        /** The secret store did not hand the list over. Reading again, at the next launch, may. */
        data class Store(val detail: String?) : Unread {
            override val message get() = "Couldn't read the key list: $detail. Keys can't be changed until it can be read."
        }

        /**
         * A stored key's check failed: that key is left out, and the ones
         * that did check are listed. The next launch checks again.
         */
        data class Check(val reason: String) : Unread {
            override val message
                get() = "Couldn't read the whole key list: a stored key could not be checked ($reason). " +
                    "Keys can't be changed until it can be read."
        }

        /** What is stored is not a key list, and never will be: the only one [reset] discards. */
        data object Undecodable : Unread {
            override val message get() = "The stored key list can't be decoded. Keys can't be changed until it is reset."
        }
    }

    private val _unread = MutableStateFlow<Unread?>(null)

    /**
     * Why the stored list wasn't read in full, or null once it was (an absent
     * entry counts: a fresh install genuinely has no keys). While set, every
     * write is refused — persisting would replace the real list with this
     * partial view. The list is read once, when the app starts.
     */
    val unread: StateFlow<Unread?> = _unread.asStateFlow()

    init {
        val json = try {
            secrets.get(KEY_LIST)
        } catch (e: SecretStoreException) {
            _unread.value = Unread.Store(e.message)
            null
        }
        if (json != null) {
            // Only what the parser refuses is undecodable, and so open to a
            // reset: anything else it throws says nothing about the list.
            val parsed = try {
                JSONArray(json)
            } catch (_: JSONException) {
                null
            }
            if (parsed == null) {
                // Undecodable JSON is never an empty list.
                _unread.value = Unread.Undecodable
            } else {
                // A record whose secret the core refuses is not a key — drop it
                // from the view rather than carry one that can never connect;
                // the pruned list lands on disk with the next add, rename or
                // delete. A check that failed says nothing about its record,
                // which may be a key: it is left out of the view, the keys
                // that did check stay usable, and nothing is written over the
                // stored list.
                val loaded = ArrayList<Key>()
                for (obj in (0 until parsed.length()).mapNotNull { parsed.optJSONObject(it) }) {
                    val secret = obj.optString("secret", "")
                    when (val checked = check(secret)) {
                        is SecretKeyCheck.Valid -> loaded += Key(obj.optString("id"), obj.optString("name", "Unnamed"), secret, checked.publicKeyId)
                        is SecretKeyCheck.Refused -> {}
                        is SecretKeyCheck.Failed -> _unread.value = Unread.Check(checked.reason)
                    }
                }
                _keys.value = loaded
            }
        }
    }

    /**
     * Discard a stored list that cannot be decoded, so that keys can be kept
     * again: nothing else would ever clear it short of the app's data.
     * Returns an error message when the removal didn't land. Any other unread
     * list is left alone: its keys may be fine.
     */
    @Synchronized
    fun reset(): String? {
        if (_unread.value != Unread.Undecodable) return null
        try {
            secrets.remove(KEY_LIST)
        } catch (e: SecretStoreException) {
            return "Couldn't remove the stored key list: ${e.message}"
        }
        _unread.value = null
        return null
    }

    fun key(id: String): Key? = _keys.value.firstOrNull { it.id == id }

    /**
     * Validate and add a key: the name follows the profile-name rules and the
     * secret must parse. The same keypair twice under two names is an
     * accidental re-add, not a use case. Returns the key, or an error message.
     */
    @Synchronized
    fun add(rawName: String, rawSecret: String): Result<Key> {
        _unread.value?.let { return Result.failure(AuthKeyStoreException(it.message)) }
        val name = when (val r = validated(rawName, excluding = null)) {
            is Validated.Ok -> r.name
            is Validated.Err -> return Result.failure(AuthKeyStoreException(r.message))
        }
        val secret = rawSecret.trim()
        val publicKeyId = when (val checked = check(secret)) {
            is SecretKeyCheck.Valid -> checked.publicKeyId
            is SecretKeyCheck.Refused -> return Result.failure(AuthKeyStoreException(checked.why.message))
            // Not called invalid: the check said nothing about the secret.
            is SecretKeyCheck.Failed -> return Result.failure(AuthKeyStoreException("The key could not be checked: ${checked.reason}."))
        }
        _keys.value.firstOrNull { it.publicKeyId == publicKeyId }?.let {
            return Result.failure(AuthKeyStoreException("Key \"${it.name}\" already holds this secret."))
        }
        val key = Key(UUID.randomUUID().toString(), name, secret, publicKeyId)
        val previous = _keys.value
        _keys.value = previous + key
        persist()?.let {
            _keys.value = previous
            return Result.failure(AuthKeyStoreException(it))
        }
        return Result.success(key)
    }

    /** Rename `id`; returns a user-facing error message, or null on success. */
    @Synchronized
    fun rename(id: String, newName: String): String? {
        _unread.value?.let { return it.message }
        val previous = _keys.value
        val index = previous.indexOfFirst { it.id == id }
        if (index < 0) return "That key is no longer in the list."
        val name = when (val r = validated(newName, excluding = id)) {
            is Validated.Ok -> r.name
            is Validated.Err -> return r.message
        }
        _keys.value = previous.toMutableList().also { it[index] = it[index].copy(name = name) }
        persist()?.let {
            _keys.value = previous
            return it
        }
        return null
    }

    /**
     * Delete `id`; returns an error message when the removal couldn't be written
     * back. Profiles already saved with this key keep working: their own copy
     * of the secret is what connects.
     */
    @Synchronized
    fun delete(id: String): String? {
        _unread.value?.let { return it.message }
        val previous = _keys.value
        if (previous.none { it.id == id }) return null
        _keys.value = previous.filter { it.id != id }
        persist()?.let {
            _keys.value = previous
            return it
        }
        return null
    }

    private sealed class Validated {
        class Ok(val name: String) : Validated()
        class Err(val message: String) : Validated()
    }

    private fun validated(raw: String, excluding: String?): Validated {
        val own = excluding?.let { key(it)?.name }
        val others = _keys.value.filter { it.id != excluding }.map { it.name }
        return when (val r = TunnelNames.validate(raw, others, excluding = own)) {
            is NameResult.Valid -> Validated.Ok(r.name)
            is NameResult.Invalid -> Validated.Err(
                when (r.error) {
                    TunnelNameError.EMPTY -> "Key name is required."
                    TunnelNameError.DUPLICATE -> "Another key is already named that."
                },
            )
        }
    }

    /** Write the whole list back; returns a user-facing error message on failure. */
    private fun persist(): String? {
        _unread.value?.let { return it.message }
        val array = JSONArray()
        _keys.value.forEach {
            array.put(JSONObject().put("id", it.id).put("name", it.name).put("secret", it.secret))
        }
        return try {
            secrets.put(KEY_LIST, array.toString())
            null
        } catch (e: SecretStoreException) {
            "Couldn't save the key list: ${e.message}"
        }
    }

    private companion object {
        const val KEY_LIST = "auth-keys"
    }
}

class AuthKeyStoreException(message: String) : Exception(message)
