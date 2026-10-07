package dev.parthd.android.auth

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.io.File
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private const val BLOB_KEY = "credential.v1"

/** Robolectric has no AndroidKeyStore provider, so a plain JCE key stands in for the Keystore one. */
private class JceKeyProvider : SecretKeyProvider {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    override fun key() = key
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CredentialStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val keys = JceKeyProvider()
    private val prefs get() = context.getSharedPreferences("credential", Context.MODE_PRIVATE)

    private fun putBlob(value: String) = check(prefs.edit().putString(BLOB_KEY, value).commit())

    private fun storedSealed(): ByteArray = Base64.decode(prefs.getString(BLOB_KEY, null)!!, Base64.NO_WRAP)

    /** Seals [plain] exactly as [CredentialStore.save] does: IV, then AES-GCM ciphertext with the store's AAD. */
    private fun seal(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.key())
        cipher.updateAAD("anDroid.credential.v1".encodeToByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain.encodeToByteArray()), Base64.NO_WRAP)
    }

    private fun storedBytes(): ByteArray {
        val raw = context.getSharedPreferences("credential", Context.MODE_PRIVATE).all.values.joinToString("") { it.toString() }
        val file = File(context.dataDir, "shared_prefs/credential.xml")
        val onDisk = if (file.exists()) file.readText() else ""
        return (raw + onDisk).encodeToByteArray() + Base64.decode(raw, Base64.NO_WRAP)
    }

    /** What a new process would read: the prefs file as it is on disk, opened under a fresh name so the in-memory copy is skipped. */
    private fun loadAfterProcessDeath(): Credential? {
        val dir = File(context.dataDir, "shared_prefs")
        val name = "reborn-${System.nanoTime()}"
        File(dir, "credential.xml").takeIf { it.exists() }?.copyTo(File(dir, "$name.xml"))
        return CredentialStore(context, keys, name).load()
    }

    private fun ByteArray.contains(needle: String): Boolean {
        val n = needle.encodeToByteArray()
        return (0..size - n.size).any { i -> n.indices.all { this[i + it] == n[it] } }
    }

    @Test
    fun apiKeyRoundTripsEncrypted() {
        val key = "test-api-key-0123456789abcdefghijklmnopqrstuvwxyz"
        CredentialStore(context, keys).save(Credential.ApiKey(key))

        assertEquals(Credential.ApiKey(key), CredentialStore(context, keys).load())
        val stored = storedBytes()
        assertTrue(stored.isNotEmpty())
        assertFalse(stored.contains(key))
        assertFalse(stored.contains("api_key"))
    }

    @Test
    fun workOsRoundTripsEncrypted() {
        val credential = Credential.WorkOs(
            accessToken = "eyJhbGciOiJSUzI1NiJ9.eyJleHAiOjE3OTAwMDAwMDB9.signature-part",
            refreshToken = "refresh-token-literal-42",
            expiresAtMillis = 1_790_000_000_000,
        )
        CredentialStore(context, keys).save(credential)

        assertEquals(credential, CredentialStore(context, keys).load())
        val stored = storedBytes()
        assertFalse(stored.contains("signature-part"))
        assertFalse(stored.contains("refresh-token-literal-42"))
    }

    @Test
    fun clearRemovesTheCredential() {
        val store = CredentialStore(context, keys)
        store.save(Credential.ApiKey("test-key-to-be-cleared"))
        store.clear()

        assertNull(store.load())
        assertNull(CredentialStore(context, keys).load())
        assertTrue(context.getSharedPreferences("credential", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun logOutIsOnDiskWhenItReturns() {
        val store = CredentialStore(context, keys)
        store.save(Credential.ApiKey("test-key-logged-out"))
        assertEquals(Credential.ApiKey("test-key-logged-out"), loadAfterProcessDeath())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val auth = AuthController(store, WorkOsAuth(OkHttpClient()), validate = {}, scope = scope)
        assertEquals(AuthState.SignedIn(Credential.ApiKey("test-key-logged-out")), auth.state.value)

        auth.signOut()

        assertNull(loadAfterProcessDeath())
        scope.cancel()
    }

    @Test
    fun aDifferentKeyCannotReadItAndTheBlobIsDropped() {
        CredentialStore(context, keys).save(Credential.ApiKey("test-other-key"))

        assertNull(CredentialStore(context, JceKeyProvider()).load())
        assertFalse(prefs.contains(BLOB_KEY))
        assertNull(CredentialStore(context, keys).load())
    }

    @Test
    fun aBlobThatIsNotBase64IsDropped() {
        putBlob("not-base64!!!")

        assertNull(CredentialStore(context, keys).load())
        assertFalse(prefs.contains(BLOB_KEY))
    }

    @Test
    fun aTruncatedBlobIsDropped() {
        CredentialStore(context, keys).save(Credential.ApiKey("test-key-truncated"))
        val whole = storedSealed()

        for (length in listOf(whole.size - 1, 27, 11)) {
            putBlob(Base64.encodeToString(whole.copyOf(length), Base64.NO_WRAP))

            assertNull("length $length", CredentialStore(context, keys).load())
            assertFalse("length $length", prefs.contains(BLOB_KEY))
        }
    }

    @Test
    fun aSealedPlaintextThatIsNotACredentialIsDropped() {
        for (plain in listOf("not json at all", """{"type":"password","value":"x"}""")) {
            putBlob(seal(plain))

            assertNull(plain, CredentialStore(context, keys).load())
            assertFalse(plain, prefs.contains(BLOB_KEY))
        }
    }

    @Test
    fun aSealedCredentialInTheSameFormatLoads() {
        putBlob(seal("""{"type":"api_key","key":"test-key-hand-sealed"}"""))

        assertEquals(Credential.ApiKey("test-key-hand-sealed"), CredentialStore(context, keys).load())
    }

    @Test
    fun anInvalidatedKeyDropsTheBlob() {
        CredentialStore(context, keys).save(Credential.ApiKey("test-key-invalidated"))

        assertNull(CredentialStore(context, SecretKeyProvider { throw KeyPermanentlyInvalidatedException() }).load())
        assertFalse(prefs.contains(BLOB_KEY))
    }

    @Test
    fun aKeystoreThatIsBrieflyUnavailableKeepsTheBlob() {
        CredentialStore(context, keys).save(Credential.ApiKey("test-key-survives"))
        val failures = listOf(
            KeyStoreException("Keystore is not initialized"),
            UnrecoverableKeyException("Failed to obtain information about key"),
            ProviderException("Keystore operation failed"),
        )

        for (failure in failures) {
            assertNull(failure.message, CredentialStore(context, SecretKeyProvider { throw failure }).load())
            assertTrue(failure.message, prefs.contains(BLOB_KEY))
        }
        assertEquals(Credential.ApiKey("test-key-survives"), CredentialStore(context, keys).load())
    }
}
