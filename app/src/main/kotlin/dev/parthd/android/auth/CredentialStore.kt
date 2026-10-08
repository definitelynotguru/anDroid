package dev.parthd.android.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

fun interface SecretKeyProvider {
    fun key(): SecretKey
}

/** An AES-256 key that never leaves the Android Keystore. */
class KeystoreKeyProvider(private val alias: String = "anDroid.credential") : SecretKeyProvider {
    override fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}

interface CredentialVault {
    fun save(credential: Credential)

    fun load(): Credential?

    fun clear()
}

/** Holds the one signed-in [Credential], encrypted with AES-GCM, in app-private preferences. */
class CredentialStore(
    context: Context,
    private val keys: SecretKeyProvider,
    fileName: String = "credential",
) : CredentialVault {
    private val prefs = context.getSharedPreferences(fileName, Context.MODE_PRIVATE)

    override fun save(credential: Credential) {
        val plain = json.encodeToString(Credential.serializer(), credential).encodeToByteArray()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The Keystore picks the IV itself and refuses one from the caller.
        cipher.init(Cipher.ENCRYPT_MODE, keys.key())
        cipher.updateAAD(AAD)
        val sealed = cipher.iv + cipher.doFinal(plain)
        prefs.edit(commit = true) { putString(KEY, Base64.encodeToString(sealed, Base64.NO_WRAP)) }
    }

    /**
     * Null when nothing is saved or the Keystore cannot be used right now. The blob is dropped
     * only when it can never be read: the key is gone or invalidated (for example after a
     * restore), or the blob is corrupt.
     */
    override fun load(): Credential? {
        val stored = prefs.getString(KEY, null) ?: return null
        return try {
            val sealed = Base64.decode(stored, Base64.NO_WRAP)
            if (sealed.size < IV_BYTES + TAG_BITS / 8) return drop()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keys.key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            cipher.updateAAD(AAD)
            val plain = cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
            json.decodeFromString(Credential.serializer(), plain.decodeToString())
        } catch (e: AEADBadTagException) {
            drop()
        } catch (e: KeyPermanentlyInvalidatedException) {
            drop()
        } catch (e: SerializationException) {
            drop()
        } catch (e: IllegalArgumentException) {
            drop()
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: ProviderException) {
            null
        }
    }

    private fun drop(): Credential? {
        clear()
        return null
    }

    override fun clear() {
        prefs.edit(commit = true) { remove(KEY) }
    }

    private companion object {
        const val KEY = "credential.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val AAD = "anDroid.credential.v1".encodeToByteArray()
        val json = Json { ignoreUnknownKeys = true }
    }
}
