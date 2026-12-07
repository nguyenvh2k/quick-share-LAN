package me.meocoder.quickshare.protocol

import com.google.protobuf.ByteString
import com.google.security.cryptauth.lib.securemessage.SecureMessageProto as S
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal fun ByteArray.bs(): ByteString = ByteString.copyFrom(this)
internal fun hash(bytes: ByteArray, algorithm: String = "SHA-256"): ByteArray =
    MessageDigest.getInstance(algorithm).digest(bytes)
internal fun randomBytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)
internal fun hmac(key: ByteArray, bytes: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, "HmacSHA256")); doFinal(bytes)
}
/** RFC 5869 / SHA-256; UKEY2 also uses this after its P256_SHA512 commitment. */
internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, size: Int = 32): ByteArray {
    require(size in 1..8160)
    val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
    var previous = byteArrayOf()
    val output = java.io.ByteArrayOutputStream()
    for (counter in 1..((size + 31) / 32)) {
        previous = hmac(prk, previous + info + byteArrayOf(counter.toByte()))
        output.write(previous)
    }
    return output.toByteArray().copyOf(size)
}
internal object P256 {
    private val params = AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)
    fun generate(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1")); generateKeyPair()
    }
    fun encode(key: PublicKey): ByteArray {
        val point = (key as ECPublicKey).w
        return S.GenericPublicKey.newBuilder().setType(S.PublicKeyType.EC_P256)
            .setEcP256PublicKey(S.EcP256PublicKey.newBuilder()
                .setX(point.affineX.toByteArray().bs()).setY(point.affineY.toByteArray().bs()))
            .build().toByteArray()
    }
    fun decode(bytes: ByteArray): PublicKey {
        val generic = S.GenericPublicKey.parseFrom(bytes)
        require(generic.type == S.PublicKeyType.EC_P256 && generic.hasEcP256PublicKey())
        val point = generic.ecP256PublicKey
        require(point.x.size() in 1..33 && point.y.size() in 1..33)
        val x = BigInteger(point.x.toByteArray())
        val y = BigInteger(point.y.toByteArray())
        val p = (params.curve.field as java.security.spec.ECFieldFp).p
        require(x.signum() >= 0 && x < p && y.signum() >= 0 && y < p)
        require(y.modPow(BigInteger.valueOf(2), p) ==
            (x.modPow(BigInteger.valueOf(3), p) + params.curve.a * x + params.curve.b).mod(p))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
    }
    fun shared(pair: KeyPair, peer: PublicKey): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(pair.private); doPhase(peer, true)
        hash(generateSecret())
    }
}
