package top.wkbin.taixu.runtime.virtualdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayGuardTest {
    @Test
    fun `fails with DISPLAY_UNAVAILABLE instead of falling back to main display 0`() {
        val nullDisplay = VirtualDisplayGuard.requireLiveVirtualDisplay(null, serverReady = true, sessionId = "default")
        assertTrue(nullDisplay.isFailure)
        assertTrue(nullDisplay.exceptionOrNull()!!.message!!.contains(VirtualDisplayGuard.ERROR_DISPLAY_UNAVAILABLE))

        val mainDisplayId = VirtualDisplayGuard.requireLiveVirtualDisplay(0, serverReady = true, sessionId = "default")
        assertTrue(mainDisplayId.isFailure)
        assertTrue(mainDisplayId.exceptionOrNull()!!.message!!.contains(VirtualDisplayGuard.ERROR_DISPLAY_UNAVAILABLE))

        val deadServer = VirtualDisplayGuard.requireLiveVirtualDisplay(12, serverReady = false, sessionId = "default")
        assertTrue(deadServer.isFailure)
        assertTrue(deadServer.exceptionOrNull()!!.message!!.contains(VirtualDisplayGuard.ERROR_DISPLAY_UNAVAILABLE))

        val live = VirtualDisplayGuard.requireLiveVirtualDisplay(12, serverReady = true, sessionId = "default")
        assertTrue(live.isSuccess)
        assertEquals(12, live.getOrNull())
    }
}
