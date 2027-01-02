package eu.kanade.tachiyomi.extension.id.cosmicscansid

import android.util.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
class ImageConfigResponse(val data: ImageConfig)

@Serializable
class ImageConfig(
    val turnstileSiteKey: String,
    val protectionEnabled: Boolean,
)

@Serializable
class ImageSessionRequest(
    @SerialName("turnstile_token") private val turnstileToken: String,
    @SerialName("chapter_slug") private val chapterSlug: String,
    @SerialName("pub") private val publicKey: String,
    @SerialName("dev") private val deviceKey: String,
)

@Serializable
class ImageSessionResponse(val data: SealedImageSession)

@Serializable
class SealedImageSession(
    val sessionId: String,
    val sealed: SealedKeys,
    @SerialName("v") val version: Int = 1,
)

@Serializable
class SealedKeys(
    @SerialName("pub") val publicKey: String,
    @SerialName("iv") val nonce: String,
    @SerialName("ct") val ciphertext: String,
)

internal class ImageSession(
    private val sessionId: String,
    private val signKey: ByteArray,
    private val maskKey: ByteArray,
    val pageCount: Int,
    private val version: Int,
    private val deviceKey: PrivateKey,
) {
    // Display page to the index the server serves it under
    private val realIndices: IntArray = run {
        val traps = if (version >= 2) trapIndices(pageCount) else emptyList()
        val order = if (version == 3) shuffledOrder(pageCount) else IntArray(pageCount) { it }
        val inverse = IntArray(pageCount)
        order.forEachIndexed { i, page -> inverse[page] = i }
        IntArray(pageCount) { page ->
            traps.fold(inverse[page]) { index, trap -> if (trap <= index) index + 1 else index }
        }
    }

    fun token(slug: String, page: Int): String {
        val plain = "$slug:${realIndices[page]}:${System.currentTimeMillis()}".toByteArray()
        val masked = ByteArray(plain.size) { (plain[it].toInt() xor maskKey[it % maskKey.size].toInt()).toByte() }
        val token = "$sessionId.${hmac(signKey, masked).base64Url()}.${masked.base64Url()}"
        if (version != 3) return token
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(deviceKey)
            update(masked)
            sign()
        }
        return "$token.${derToRaw(signature).base64Url()}"
    }

    private fun trapIndices(count: Int): List<Int> {
        if (count < 3) return emptyList()
        val hash = hmac(signKey, "trap".toByteArray())
        return List(1 + hash.uByte(0) % 2) { 1 + hash.uShort(1 + 2 * it) % (count - 1) }.distinct().sorted()
    }

    private fun shuffledOrder(count: Int): IntArray {
        val stream = ByteArray(2 * count)
        var offset = 0
        var counter = 0
        while (offset < stream.size) {
            val block = hmac(signKey, "shuf|${counter++}".toByteArray())
            val length = minOf(block.size, stream.size - offset)
            System.arraycopy(block, 0, stream, offset, length)
            offset += length
        }
        val order = IntArray(count) { it }
        for (i in count - 1 downTo 1) {
            val j = stream.uShort(2 * i) % (i + 1)
            val temp = order[i]
            order[i] = order[j]
            order[j] = temp
        }
        return order
    }

    // DER ECDSA signature to the raw r || s WebCrypto produces
    private fun derToRaw(der: ByteArray): ByteArray {
        val rLength = der.uByte(3)
        val r = der.copyOfRange(4, 4 + rLength)
        val s = der.copyOfRange(6 + rLength, 6 + rLength + der.uByte(5 + rLength))
        return BigInteger(1, r).toFixed() + BigInteger(1, s).toFixed()
    }
}

// Key pairs the site's reader sends with each image session
internal class ImageSessionKeys {
    private val exchange = newKeyPair()
    private val device = newKeyPair()

    val publicKey: String = (exchange.public as ECPublicKey).w.let {
        (byteArrayOf(4) + it.affineX.toFixed() + it.affineY.toFixed()).base64Url()
    }

    val deviceKey: String = device.public.encoded.base64Url()

    fun open(session: SealedImageSession): ImageSession {
        val sealed = session.sealed
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(exchange.private)
            doPhase(rawToPublicKey(sealed.publicKey.decodeBase64Url()), true)
            generateSecret()
        }
        val sessionId = session.sessionId.toByteArray()

        // HKDF-SHA256, single block (32 bytes)
        val prk = hmac(sessionId, shared)
        val key = hmac(prk, "cosmic-img-axis".toByteArray() + byteArrayOf(1))

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, sealed.nonce.decodeBase64Url()),
        )
        cipher.updateAAD(sessionId)
        val plain = cipher.doFinal(sealed.ciphertext.decodeBase64Url())
        require(plain.size == 66) { "Sesi gambar tidak valid, coba muat ulang bab" }

        return ImageSession(
            sessionId = session.sessionId,
            signKey = plain.copyOfRange(0, 32),
            maskKey = plain.copyOfRange(32, 64),
            pageCount = plain.uShort(64),
            version = session.version,
            deviceKey = device.private,
        )
    }

    private fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

    private fun rawToPublicKey(raw: ByteArray): PublicKey {
        val params = AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val point = ECPoint(
            BigInteger(1, raw.copyOfRange(1, 33)),
            BigInteger(1, raw.copyOfRange(33, 65)),
        )
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
    }
}

private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, "HmacSHA256"))
    doFinal(data)
}

private fun ByteArray.uByte(at: Int): Int = this[at].toInt() and 0xFF

private fun ByteArray.uShort(at: Int): Int = (uByte(at) shl 8) or uByte(at + 1)

private fun BigInteger.toFixed(): ByteArray {
    val bytes = toByteArray()
    val out = ByteArray(32)
    val length = minOf(bytes.size, 32)
    System.arraycopy(bytes, bytes.size - length, out, 32 - length, length)
    return out
}

private fun ByteArray.base64Url(): String = Base64.encodeToString(this, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

private fun String.decodeBase64Url(): ByteArray = Base64.decode(this, Base64.URL_SAFE)
