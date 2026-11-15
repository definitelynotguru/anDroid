package dev.parthd.android.debug

import android.app.Application
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
class NetworkMonitorTest {
    @Test
    fun onlyADifferentDefaultNetworkCountsAsASwitch() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        var switches = 0
        // The app under test registers its own monitor at startup.
        val theApps = shadowOf(manager).networkCallbacks.toSet()
        NetworkMonitor(context, DebugLog.None) { switches++ }.start()
        val callback = (shadowOf(manager).networkCallbacks - theApps).single()
        val current = manager.activeNetwork ?: ShadowNetwork.newInstance(1)

        // Registering reports the network the app is already on.
        callback.onAvailable(current)
        callback.onAvailable(current)
        assertEquals(0, switches)

        val other = ShadowNetwork.newInstance(42)
        callback.onAvailable(other)
        callback.onAvailable(other)
        assertEquals(1, switches)
    }
}
