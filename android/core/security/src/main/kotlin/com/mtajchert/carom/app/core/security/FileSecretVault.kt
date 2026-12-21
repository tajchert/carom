package com.mtajchert.carom.app.core.security

import com.mtajchert.carom.app.core.protocol.B64
import com.mtajchert.carom.app.core.protocol.Identity
import com.mtajchert.carom.app.core.protocol.toB64
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.AEADBadTagException

/** Encrypts the vault file. [AndroidKeystoreCipher] in the app; a software cipher in tests. */
interface VaultCipher {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray

    /**
     * @throws AEADBadTagException when the data fails authentication, [VaultUnreadableException] when the
     *   key is missing or invalidated; any other [GeneralSecurityException] is treated as transient.
     */
    fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray

    /** Deletes the key so a wiped vault cannot be recovered from a stale copy. */
    fun destroyKey()
}

/**
 * The stored vault cannot be decrypted. [invalidated] means the key is permanently invalidated;
 * otherwise the key was reported missing, which can be transient on some Android versions.
 */
class VaultUnreadableException(
    message: String,
    cause: Throwable? = null,
    val invalidated: Boolean = false,
) : GeneralSecurityException(message, cause)

/** The vault could not be read right now (Keystore or file error); the file is left in place. */
class VaultUnavailableException(cause: Throwable) : IOException("vault temporarily unavailable", cause)

/**
 * [SecretVault] in one encrypted file. Writes go to a temporary file that is then renamed, so
 * a crash never leaves a half-written vault. Contents are cached in memory after the first load.
 */
class FileSecretVault(
    private val file: File,
    private val cipher: VaultCipher,
    private val ioDispatcher: CoroutineDispatcher,
) : SecretVault {
    private val mutex = Mutex()
    private val state = MutableStateFlow<VaultContents?>(null)
    override val contents: StateFlow<VaultContents?> = state.asStateFlow()

    override suspend fun load(): VaultContents = mutex.withLock { loadLocked() }

    override suspend fun update(transform: (VaultContents) -> VaultContents): VaultContents = mutex.withLock {
        val next = transform(loadLocked())
        withContext(ioDispatcher) { write(next) }
        state.value = next
        next
    }

    override suspend fun wipe() = mutex.withLock {
        withContext(ioDispatcher) {
            file.delete()
            File(file.path + TMP_SUFFIX).delete()
            File(file.path + UNREADABLE_SUFFIX).delete()
            runCatching { cipher.destroyKey() }
        }
        state.value = VaultContents()
    }

    private suspend fun loadLocked(): VaultContents {
        state.value?.let { return it }
        var alwaysMissing = true
        var last: Exception? = null
        for (attempt in 0..RETRY_DELAYS_MS.size) {
            if (attempt > 0) delay(RETRY_DELAYS_MS[attempt - 1])
            try {
                val loaded = withContext(ioDispatcher) { read() }
                state.value = loaded
                return loaded
            } catch (e: VaultUnavailableException) {
                throw e
            } catch (e: VaultUnreadableException) {
                last = e
            } catch (e: GeneralSecurityException) {
                alwaysMissing = false
                last = e
            } catch (e: IOException) {
                alwaysMissing = false
                last = e
            } catch (e: ProviderException) {
                // Android Keystore reports a busy backend this way (wrapping KeyStoreException).
                alwaysMissing = false
                last = e
            } catch (e: IllegalStateException) {
                alwaysMissing = false
                last = e
            }
        }
        if (!alwaysMissing) throw VaultUnavailableException(checkNotNull(last))
        // Every attempt said the key is gone: start over, but keep the file in case the key comes back.
        withContext(ioDispatcher) {
            if (!file.renameTo(File(file.path + UNREADABLE_SUFFIX))) throw VaultUnavailableException(checkNotNull(last))
        }
        return VaultContents().also { state.value = it }
    }

    /**
     * Transient Keystore and IO errors propagate, and so does a missing key (the caller decides);
     * only provably unusable data is discarded. Authentic data this build cannot decode (a newer
     * format) is kept and reported as unavailable, without retrying.
     */
    private fun read(): VaultContents {
        if (!file.exists()) return VaultContents()
        val bytes = file.readBytes()
        val plaintext = try {
            cipher.decrypt(bytes, AAD)
        } catch (_: AEADBadTagException) {
            return unusable()
        } catch (e: VaultUnreadableException) {
            if (e.invalidated) return unusable()
            throw e
        }
        return try {
            decode(plaintext.decodeToString())
        } catch (e: IllegalArgumentException) {
            // Also covers SerializationException. The tag passed, so this is our data: never discard it.
            throw VaultUnavailableException(e)
        }
    }

    /** The data cannot be opened (restored copy, invalidated Keystore key, tampering): start over. */
    private fun unusable(): VaultContents {
        file.delete()
        return VaultContents()
    }

    private fun write(contents: VaultContents) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + TMP_SUFFIX)
        FileOutputStream(tmp).use { out ->
            out.write(cipher.encrypt(encode(contents).encodeToByteArray(), AAD))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IOException("cannot replace the vault file")
        file.parentFile?.let(::syncDirectory)
    }

    @Serializable
    private data class StoredKey(val kv: Long, val k: String, @SerialName("added_at") val addedAt: Long)

    @Serializable
    private data class Stored(
        val v: Int = 1,
        @SerialName("sign_sk") val signSk: String? = null,
        @SerialName("kx_sk") val kxSk: String? = null,
        val token: String? = null,
        val keys: List<StoredKey> = emptyList(),
        val pending: StoredPending? = null,
        val hub: String? = null,
    )

    @Serializable
    private data class StoredPending(val hub: String, @SerialName("sign_sk") val signSk: String, @SerialName("kx_sk") val kxSk: String)

    private fun encode(c: VaultContents): String = JSON.encodeToString(
        Stored.serializer(),
        Stored(
            signSk = c.identity?.signSk?.toB64(),
            kxSk = c.identity?.kxSk?.toB64(),
            token = c.deviceToken,
            keys = c.groupKeys.map { StoredKey(it.kv, it.key.toB64(), it.addedAt) },
            pending = c.pendingSetup?.let { StoredPending(it.hubUrl, it.identity.signSk.toB64(), it.identity.kxSk.toB64()) },
            hub = c.hubUrl,
        ),
    )

    private fun decode(text: String): VaultContents {
        val s = JSON.decodeFromString(Stored.serializer(), text)
        require(s.v == 1) { "unknown vault version" }
        val identity = if (s.signSk != null && s.kxSk != null) Identity(B64.decode(s.signSk), B64.decode(s.kxSk)) else null
        return VaultContents(
            identity = identity,
            deviceToken = s.token,
            groupKeys = s.keys.map { StoredGroupKey(it.kv, B64.decode(it.k), it.addedAt) },
            pendingSetup = s.pending?.let { PendingSetup(it.hub, Identity(B64.decode(it.signSk), B64.decode(it.kxSk))) },
            hubUrl = s.hub,
        )
    }

    private companion object {
        const val TMP_SUFFIX = ".tmp"
        const val UNREADABLE_SUFFIX = ".unreadable"
        /** About 8 s in all, for a Keystore that is slow right after boot. */
        val RETRY_DELAYS_MS = longArrayOf(250, 500, 1_000, 2_000, 2_000, 2_000)
        val AAD = "carom/android/vault/v1".encodeToByteArray()
        val JSON = Json { ignoreUnknownKeys = true }
    }
}

/** Flushes a directory entry change (a rename) to disk. Best effort: not every file system allows it. */
internal fun syncDirectory(dir: File) {
    try {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    } catch (_: IOException) {
    } catch (_: UnsupportedOperationException) {
    }
}
