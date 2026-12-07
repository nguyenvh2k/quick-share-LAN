package me.meocoder.quickshare.protocol

import com.google.security.cryptauth.lib.securegcm.DeviceToDeviceMessagesProto.DeviceToDeviceMessage
import com.google.security.cryptauth.lib.securegcm.SecureGcmProto as G
import com.google.security.cryptauth.lib.securemessage.SecureMessageProto as S
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class SecureCodec(private val keys: SessionKeys) {
    private var sent = 0
    private var received = 0
    @Synchronized fun encrypt(frame: ByteArray): ByteArray {
        check(sent < Int.MAX_VALUE)
        val plaintext = DeviceToDeviceMessage.newBuilder().setMessage(frame.bs())
            .setSequenceNumber(++sent).build().toByteArray()
        val iv = randomBytes(16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.encrypt, "AES"), IvParameterSpec(iv))
        }
        val metadata = G.GcmMetadata.newBuilder().setType(G.Type.DEVICE_TO_DEVICE_MESSAGE)
            .setVersion(1).build().toByteArray()
        val header = S.Header.newBuilder().setSignatureScheme(S.SigScheme.HMAC_SHA256)
            .setEncryptionScheme(S.EncScheme.AES_256_CBC).setIv(iv.bs()).setPublicMetadata(metadata.bs())
        val body = S.HeaderAndBody.newBuilder().setHeader(header)
            .setBody(cipher.doFinal(plaintext).bs()).build().toByteArray()
        return S.SecureMessage.newBuilder().setHeaderAndBody(body.bs())
            .setSignature(hmac(keys.sendMac, body).bs()).build().toByteArray()
    }
    fun decrypt(bytes: ByteArray): ByteArray {
        val message = S.SecureMessage.parseFrom(bytes)
        val signed = message.headerAndBody.toByteArray()
        // Authenticate the original wire bytes before parsing/decrypting the envelope.
        if (!MessageDigest.isEqual(hmac(keys.receiveMac, signed), message.signature.toByteArray()))
            throw ProtocolException("Message authentication failed")
        val envelope = S.HeaderAndBody.parseFrom(signed)
        val header = envelope.header
        if (header.signatureScheme != S.SigScheme.HMAC_SHA256 ||
            header.encryptionScheme != S.EncScheme.AES_256_CBC || header.iv.size() != 16 ||
            header.associatedDataLength != 0) throw ProtocolException("Unsupported secure envelope")
        val metadata = G.GcmMetadata.parseFrom(header.publicMetadata)
        if (metadata.version != 1 || metadata.type != G.Type.DEVICE_TO_DEVICE_MESSAGE)
            throw ProtocolException("Invalid secure metadata")
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.decrypt, "AES"),
                IvParameterSpec(header.iv.toByteArray()))
        }
        val decoded = DeviceToDeviceMessage.parseFrom(cipher.doFinal(envelope.body.toByteArray()))
        if (received == Int.MAX_VALUE || !decoded.hasSequenceNumber() ||
            decoded.sequenceNumber != received + 1 || !decoded.hasMessage())
            throw ProtocolException("Invalid message sequence")
        received++
        return decoded.message.toByteArray()
    }
}
