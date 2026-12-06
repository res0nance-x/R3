package r3.pke

import r3.encryption.constantTimeEquals
import r3.hash.fromUBase64
import r3.hash.hash
import r3.hash.toUBase64
import r3.io.Writable
import r3.io.serialize
import r3.io.toDataInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.security.MessageDigest

class SharedKey(val my: BigInteger, val key: ByteArray) {
	operator fun component1(): BigInteger = my
	operator fun component2(): ByteArray = key
}

class Peer(val dhPublic: BigInteger, val signPublic: BigInteger) : Writable {
	init {
		validateGroupElement(dhPublic)
		validateGroupElement(signPublic)
	}

	val key: PeerKey = PeerKey(computePeerKeyBytes(dhPublic, signPublic))

	fun verify(arr: ByteArray, sign: Signature): Boolean {
		return verify(ByteArrayInputStream(arr), sign)
	}

	fun verify(stream: InputStream, sign: Signature): Boolean {
		if (sign.h <= BigInteger.ZERO || sign.h.bitLength() > 256) return false
		if (sign.s < BigInteger.ZERO || sign.s >= subgroupOrder) return false

		val tr = generator.modPow(sign.s, prime)
			.multiply(signPublic.modPow(sign.h, prime))
			.mod(prime)
		val md = MessageDigest.getInstance("SHA-256")
		md.update("graffiti-v2-schnorr".toByteArray(Charsets.UTF_8))
		md.update(signPublic.toFixedUnsignedBytes())
		md.update(tr.toFixedUnsignedBytes())
		val th = BigInteger(1, hash(md, stream))
		return constantTimeEquals(sign.h.toFixedUnsignedBytes(32), th.toFixedUnsignedBytes(32))
	}

	fun createShared(): SharedKey {
		val y = randomDhExponent()
		val my = generator.modPow(y, prime)
		val mxy = dhPublic.modPow(y, prime)
		val kek = deriveDhSharedKey(mxy, my, dhPublic)
		return SharedKey(my, kek)
	}

	override fun write(dos: DataOutputStream) {
		val dhBytes = dhPublic.toFixedUnsignedBytes()
		dos.writeShort(dhBytes.size)
		dos.write(dhBytes)
		val signBytes = signPublic.toFixedUnsignedBytes()
		dos.writeShort(signBytes.size)
		dos.write(signBytes)
	}

	companion object {
		fun read(dis: DataInputStream): Peer {
			val dhLen = dis.readUnsignedShort()
			if (dhLen != PRIME_BYTES) {
				throw IOException("Invalid Peer dhPublic length: $dhLen")
			}
			val dhBytes = ByteArray(dhLen)
			dis.readFully(dhBytes)

			val signLen = dis.readUnsignedShort()
			if (signLen != PRIME_BYTES) {
				throw IOException("Invalid Peer signPublic length: $signLen")
			}
			val signBytes = ByteArray(signLen)
			dis.readFully(signBytes)

			return Peer(BigInteger(1, dhBytes), BigInteger(1, signBytes))
		}

		fun import(map: Map<String, String>): Peer {
			val data = map["data"]?.fromUBase64() ?: error("No data field found")
			return read(data.toDataInputStream())
		}
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (javaClass != other?.javaClass) return false
		other as Peer
		return key == other.key
	}

	override fun hashCode(): Int = key.hashCode()

	override fun toString(): String = "Peer: " + key.serialize().toUBase64()
}
