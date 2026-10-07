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
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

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
        assertNull(CredentialStore(context, keys).load())
    }
}
