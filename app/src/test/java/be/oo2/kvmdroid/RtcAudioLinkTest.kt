package be.oo2.kvmdroid

import be.oo2.kvmdroid.RtcAudioLink.Action.*
import be.oo2.kvmdroid.RtcAudioLink.PeerState.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RtcAudioLinkTest {
    @Test fun silentAudioHandshakeFallsBack() {
        val link = RtcAudioLink()
        assertNull(link.onState(DISCONNECTED))
        assertFalse(link.hasConnected)
        assertEquals(FALL_BACK, link.onTimeout())
        assertNull(link.onState(CONNECTED))
    }

    @Test fun shortDisconnectRecoversWithoutRebuilding() {
        val link = RtcAudioLink()
        assertEquals(ACTIVATE, link.onState(CONNECTED))
        assertNull(link.onState(CONNECTED))
        assertEquals(WAIT_FOR_RECOVERY, link.onState(DISCONNECTED))
        assertNull(link.onState(DISCONNECTED))
        assertEquals(ACTIVATE, link.onState(CONNECTED))
        assertNull(link.onTimeout())
    }

    @Test fun disconnectedAudioRecoversByRebuildingAfterGracePeriod() {
        val link = RtcAudioLink()
        assertEquals(ACTIVATE, link.onState(CONNECTED))
        assertEquals(WAIT_FOR_RECOVERY, link.onState(DISCONNECTED))
        assertEquals(RECONNECT, link.onTimeout())
        assertNull(link.onState(ENDED))
    }

    @Test fun terminalFailureFallsBackBeforeConnectAndRetriesAfterConnect() {
        assertEquals(FALL_BACK, RtcAudioLink().onState(ENDED))
        val link = RtcAudioLink()
        assertEquals(ACTIVATE, link.onState(CONNECTED))
        assertEquals(RECONNECT, link.onState(ENDED))
        assertNull(link.onTimeout())
    }
}
