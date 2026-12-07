package me.meocoder.quickshare.protocol

import com.google.android.gms.nearby.sharing.Protocol as P
import org.junit.Assert.*
import org.junit.Test

class IntroductionTest {
    private fun frame(type: P.V1Frame.FrameType): P.Frame {
        val v1 = P.V1Frame.newBuilder().setType(type)
        if (type == P.V1Frame.FrameType.INTRODUCTION)
            v1.setIntroduction(P.IntroductionFrame.newBuilder())
        return P.Frame.newBuilder().setVersion(P.Frame.Version.V1).setV1(v1).build()
    }
    @Test fun certificateBeforeIntroductionDoesNotRejectTransfer() {
        val frames = listOf(frame(P.V1Frame.FrameType.CERTIFICATE_INFO), frame(P.V1Frame.FrameType.INTRODUCTION)).iterator()
        assertTrue(SharingSession.awaitIntroduction { frames.next() }.v1.hasIntroduction())
    }
    @Test fun cancellationIsNeverSkipped() {
        assertThrows(TransferRejected::class.java) {
            SharingSession.awaitIntroduction { frame(P.V1Frame.FrameType.CANCEL) }
        }
    }
    @Test fun unknownMessageIncludesActualType() {
        val error = assertThrows(ProtocolException::class.java) {
            SharingSession.awaitIntroduction { frame(P.V1Frame.FrameType.RESPONSE) }
        }
        assertTrue(error.message!!.contains("RESPONSE"))
    }
    @Test fun endlessCertificatesAreBounded() {
        assertThrows(ProtocolException::class.java) {
            SharingSession.awaitIntroduction { frame(P.V1Frame.FrameType.CERTIFICATE_INFO) }
        }
    }
}
