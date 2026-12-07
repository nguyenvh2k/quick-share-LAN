package me.meocoder.quickshare.protocol

import com.google.security.cryptauth.lib.securegcm.UkeyProto as U
import java.security.MessageDigest

internal data class SessionKeys(val encrypt: ByteArray, val sendMac: ByteArray,
    val decrypt: ByteArray, val receiveMac: ByteArray, val pin: String)

internal object Handshake {
    private const val NEXT = "AES_256_CBC-HMAC_SHA256"
    private fun message(type: U.Ukey2Message.Type, bytes: ByteArray): ByteArray =
        U.Ukey2Message.newBuilder().setMessageType(type).setMessageData(bytes.bs()).build().toByteArray()
    private fun unwrap(bytes: ByteArray, type: U.Ukey2Message.Type): ByteArray {
        val msg = U.Ukey2Message.parseFrom(bytes)
        if (msg.messageType != type || !msg.hasMessageData()) throw ProtocolException("Unexpected UKEY2 message")
        return msg.messageData.toByteArray()
    }
    fun client(wire: WireConnection): SessionKeys {
        val pair = P256.generate()
        val finish = message(U.Ukey2Message.Type.CLIENT_FINISH, U.Ukey2ClientFinished.newBuilder()
            .setPublicKey(P256.encode(pair.public).bs()).build().toByteArray())
        val init = message(U.Ukey2Message.Type.CLIENT_INIT, U.Ukey2ClientInit.newBuilder()
            .setVersion(1).setRandom(randomBytes(32).bs()).setNextProtocol(NEXT)
            .addCipherCommitments(U.Ukey2ClientInit.CipherCommitment.newBuilder()
                .setHandshakeCipher(U.Ukey2HandshakeCipher.P256_SHA512)
                .setCommitment(hash(finish, "SHA-512").bs())).build().toByteArray())
        wire.write(init)
        val reply = wire.read()
        val server = U.Ukey2ServerInit.parseFrom(unwrap(reply, U.Ukey2Message.Type.SERVER_INIT))
        if (server.version != 1 || server.random.size() != 32 ||
            server.handshakeCipher != U.Ukey2HandshakeCipher.P256_SHA512 || !server.hasPublicKey())
            throw ProtocolException("Unsupported UKEY2 server")
        val shared = P256.shared(pair, P256.decode(server.publicKey.toByteArray()))
        wire.write(finish)
        return derive(shared, init + reply, true)
    }
    fun server(wire: WireConnection): SessionKeys {
        val init = wire.read()
        val client = U.Ukey2ClientInit.parseFrom(unwrap(init, U.Ukey2Message.Type.CLIENT_INIT))
        if (client.version != 1 || client.random.size() != 32 || client.nextProtocol != NEXT)
            throw ProtocolException("Unsupported UKEY2 client")
        val commitments = client.cipherCommitmentsList.filter {
            it.handshakeCipher == U.Ukey2HandshakeCipher.P256_SHA512
        }
        if (commitments.size != 1 || commitments.single().commitment.size() != 64)
            throw ProtocolException("Invalid UKEY2 commitment")
        val pair = P256.generate()
        val reply = message(U.Ukey2Message.Type.SERVER_INIT, U.Ukey2ServerInit.newBuilder()
            .setVersion(1).setRandom(randomBytes(32).bs())
            .setHandshakeCipher(U.Ukey2HandshakeCipher.P256_SHA512)
            .setPublicKey(P256.encode(pair.public).bs()).build().toByteArray())
        wire.write(reply)
        val finish = wire.read()
        if (!MessageDigest.isEqual(hash(finish, "SHA-512"), commitments.single().commitment.toByteArray()))
            throw ProtocolException("UKEY2 commitment mismatch")
        val parsed = U.Ukey2ClientFinished.parseFrom(unwrap(finish, U.Ukey2Message.Type.CLIENT_FINISH))
        if (!parsed.hasPublicKey()) throw ProtocolException("Missing public key")
        return derive(P256.shared(pair, P256.decode(parsed.publicKey.toByteArray())), init + reply, false)
    }
    private fun derive(shared: ByteArray, transcript: ByteArray, client: Boolean): SessionKeys {
        val auth = hkdf(shared, "UKEY2 v1 auth".toByteArray(), transcript)
        val next = hkdf(shared, "UKEY2 v1 next".toByteArray(), transcript)
        val c = hkdf(next, hash("D2D".toByteArray()), "client".toByteArray())
        val s = hkdf(next, hash("D2D".toByteArray()), "server".toByteArray())
        val salt = hash("SecureMessage".toByteArray())
        val send = if (client) c else s
        val receive = if (client) s else c
        return SessionKeys(hkdf(send, salt, "ENC:2".toByteArray()),
            hkdf(send, salt, "SIG:1".toByteArray()), hkdf(receive, salt, "ENC:2".toByteArray()),
            hkdf(receive, salt, "SIG:1".toByteArray()), confirmationPin(auth))
    }
    internal fun confirmationPin(auth: ByteArray): String {
        var multiplier = 1
        var result = 0
        for (byte in auth) {
            result = (result + byte.toInt() * multiplier) % 9973
            multiplier = multiplier * 31 % 9973
        }
        return kotlin.math.abs(result).toString().padStart(4, '0')
    }
}
