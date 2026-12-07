package me.meocoder.quickshare.protocol

import com.google.android.gms.nearby.sharing.Protocol as P
import org.junit.Assert.*
import org.junit.Test

class ReceiveControlTest {
    private fun response(status: P.ConnectionResponseFrame.Status?): P.Frame {
        val v1 = P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.RESPONSE)
        if (status != null) v1.setConnectionResponse(P.ConnectionResponseFrame.newBuilder().setStatus(status))
        return P.Frame.newBuilder().setVersion(P.Frame.Version.V1).setV1(v1).build()
    }
    @Test fun acceptsSenderConsentResponseDuringReceive() {
        SharingSession.handleReceiveControl(response(P.ConnectionResponseFrame.Status.ACCEPT))
    }
    @Test fun senderRejectionIsNotIgnored() {
        for (status in P.ConnectionResponseFrame.Status.values().filter { it != P.ConnectionResponseFrame.Status.ACCEPT }) {
            assertThrows(TransferRejected::class.java) { SharingSession.handleReceiveControl(response(status)) }
        }
    }
    @Test fun missingResponseBodyIsNotAccepted() {
        assertThrows(ProtocolException::class.java) { SharingSession.handleReceiveControl(response(null)) }
    }
}
