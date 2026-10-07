package dev.parthd.android.machines

import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** Runs only with `FACTORY_API_KEY` set: lists the real computers and merges them. */
class LiveMachinesTest {
    @Test
    fun theRealApiListsBothMachines() = runBlocking {
        val apiKey = System.getenv("FACTORY_API_KEY")
        assumeNotNull("no FACTORY_API_KEY", apiKey)

        val machines = mergeMachines(FactoryRest(apiKey!!, OkHttpClient()).listComputers(), emptyMap())

        val byId = machines.associateBy { it.id }
        assertEquals(Kind.MANAGED, byId.getValue("c013dca0-a744-4950-9eaa-e1665d0a4a50").kind)
        assertEquals(Kind.BYOM, byId.getValue("88546a50-5e70-468a-99db-dfd901f2ff2c").kind)
        assertTrue(machines.all { it.relayClientUrl == "wss://relay.factory.ai/v0/computer/${it.id}/client" })
    }
}
