package r3.pke

import r3.encryption.hkdfSha256
import r3.encryption.pbkdf2Sha256
import r3.hash.hash
import r3.hash.hash256
import r3.io.Writable
import r3.io.readBigInteger
import r3.io.write
import r3.util.srnd
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.math.BigInteger
import java.security.MessageDigest

val prime = BigInteger(
	"""FFFFFFFF FFFFFFFF C90FDAA2 2168C234 C4C6628B 80DC1CD1
29024E08 8A67CC74 020BBEA6 3B139B22 514A0879 8E3404DD
EF9519B3 CD3A431B 302B0A6D F25F1437 4FE1356D 6D51C245
E485B576 625E7EC6 F44C42E9 A637ED6B 0BFF5CB6 F406B7ED
EE386BFB 5A899FA5 AE9F2411 7C4B1FE6 49286651 ECE45B3D
C2007CB8 A163BF05 98DA4836 1C55D39A 69163FA8 FD24CF5F
83655D23 DCA3AD96 1C62F356 208552BB 9ED52907 7096966D
670C354E 4ABC9804 F1746C08 CA18217C 32905E46 2E36CE3B
E39E772C 180E8603 9B2783A2 EC07A28F B5C55DF0 6F4C52C9
DE2BCBF6 95581718 3995497C EA956AE5 15D22618 98FA0510
15728E5A 8AAAC42D AD33170D 04507A33 A85521AB DF1CBA64
ECFB8504 58DBEF0A 8AEA7157 5D060C7D B3970F85 A6E1E4C7
ABF5AE8C DB0933D7 1E8C94E0 4A25619D CEE3D226 1AD2EE6B
F12FFA06 D98A0864 D8760273 3EC86A64 521F2B18 177B200C
BBE11757 7A615D6C 770988C0 BAD946E2 08E24FA0 74E5AB31
43DB5BFC E0FD108E 4B82D120 A9210801 1A723C12 A787E6D7
88719A10 BDBA5B26 99C32718 6AF4E23C 1A946834 B6150BDA
2583E9CA 2AD44CE8 DBBBC2DB 04DE8EF9 2E8EFC14 1FBECAA6
287C5947 4E6BC05D 99B2964F A090C3A2 233BA186 515BE7ED
1F612970 CEE2D7AF B81BDD76 2170481C D0069127 D5B05AA9
93B4EA98 8D8FDDC1 86FFB7DC 90A6C08F 4DF435C9 34063199
FFFFFFFF FFFFFFFF""".replace(Regex("\\s+"), ""), 16
)

val primeBits = prime.bitLength()
const val PRIME_BYTES = 512
const val IDENTITY_PBKDF2_ITERATIONS = 210_000
val subgroupOrder: BigInteger = prime.subtract(BigInteger.ONE).shiftRight(1)
val generator: BigInteger = BigInteger.TWO

fun BigInteger.toFixedUnsignedBytes(size: Int = PRIME_BYTES): ByteArray {
	require(signum() >= 0) { "BigInteger must be non-negative" }
	val raw = toByteArray()
	val bytes = if (raw.size > 1 && raw[0] == 0.toByte()) {
		raw.copyOfRange(1, raw.size)
	} else {
		raw
	}
	require(bytes.size <= size) { "BigInteger exceeds $size bytes: ${bytes.size}" }
	val out = ByteArray(size)
	System.arraycopy(bytes, 0, out, size - bytes.size, bytes.size)
	return out
}

fun isValidGroupElement(value: BigInteger): Boolean {
	if (value < BigInteger.TWO || value > prime - BigInteger.TWO) return false
	return value.modPow(subgroupOrder, prime) == BigInteger.ONE
}

fun validateGroupElement(value: BigInteger) {
	require(isValidGroupElement(value)) { "Value is not a valid prime-order subgroup element" }
}

fun randomDhExponent(): BigInteger {
	val range = subgroupOrder - BigInteger.TWO
	return BigInteger(1, srnd.getByteArray(64)).mod(range) + BigInteger.TWO
}

fun randomSchnorrNonce(): BigInteger {
	val range = subgroupOrder - BigInteger.TWO
	return BigInteger(1, srnd.getByteArray(528)).mod(range) + BigInteger.TWO
}

fun computePeerKeyBytes(dhPublic: BigInteger, signPublic: BigInteger): ByteArray {
	val baos = ByteArrayOutputStream(20 + PRIME_BYTES * 2)
	baos.write("graffiti-v2-peer-key".toByteArray(Charsets.UTF_8))
	baos.write(dhPublic.toFixedUnsignedBytes())
	baos.write(signPublic.toFixedUnsignedBytes())
	return baos.toByteArray().hash256()
}

fun deriveDhSharedKey(
	sharedSecret: BigInteger,
	ephemeralPublic: BigInteger,
	staticPublic: BigInteger,
	info: String = "graffiti-v2-dh-kek"
): ByteArray {
	require(sharedSecret > BigInteger.ONE && sharedSecret < prime) { "Invalid DH shared secret" }
	val salt = ephemeralPublic.toFixedUnsignedBytes() + staticPublic.toFixedUnsignedBytes()
	return hkdfSha256(
		ikm = sharedSecret.toFixedUnsignedBytes(),
		salt = salt,
		info = info.toByteArray(Charsets.UTF_8),
		length = 32
	)
}

fun buildMetaSignTranscript(
	author: PeerKey,
	recipient: IdentityKey,
	my: BigInteger,
	ePass: ByteArray,
	contentKey: ContentKey,
	eMeta: ByteArray
): ByteArray {
	val baos = ByteArrayOutputStream()
	DataOutputStream(baos).use { dos ->
		dos.write("graffiti-v2-emeta".toByteArray(Charsets.UTF_8))
		dos.write(author.arr)
		dos.write(recipient.arr)
		dos.write(my.toFixedUnsignedBytes())
		dos.writeInt(ePass.size)
		dos.write(ePass)
		dos.write(contentKey.arr)
		dos.writeInt(eMeta.size)
		dos.write(eMeta)
	}
	return baos.toByteArray()
}

class Identity(
	val dhSecret: BigInteger,
	val signSecret: BigInteger
) : Writable {
	init {
		require(dhSecret >= BigInteger.TWO && dhSecret < subgroupOrder) {
			"dhSecret out of subgroup range"
		}
		require(signSecret >= BigInteger.TWO && signSecret < subgroupOrder) {
			"signSecret out of subgroup range"
		}
	}

	val dhPublic: BigInteger = generator.modPow(dhSecret, prime)
	val signPublic: BigInteger = generator.modPow(signSecret, prime)
	val key: IdentityKey = IdentityKey(computePeerKeyBytes(dhPublic, signPublic))

	constructor() : this(randomDhExponent(), randomSchnorrNonce())

	constructor(str: String) : this(
		pbkdf2Sha256(
			password = str.toCharArray(),
			salt = "graffiti-v2-identity-seed".toByteArray(Charsets.UTF_8),
			iterations = IDENTITY_PBKDF2_ITERATIONS,
			keyLengthBytes = 32
		)
	)

	constructor(seed: ByteArray) : this(
		deriveSecretFromSeed(seed, "dh-secret", 64),
		deriveSecretFromSeed(seed, "sign-secret", 528)
	)

	fun sign(istream: InputStream): Signature {
		val k = randomSchnorrNonce()
		val r = generator.modPow(k, prime)
		val md = MessageDigest.getInstance("SHA-256")
		md.update("graffiti-v2-schnorr".toByteArray(Charsets.UTF_8))
		md.update(signPublic.toFixedUnsignedBytes())
		md.update(r.toFixedUnsignedBytes())
		val h = BigInteger(1, hash(md, istream))
		val xh = (signSecret * h).mod(subgroupOrder)
		val s = (k - xh + subgroupOrder).mod(subgroupOrder)
		return Signature(h, s)
	}

	fun sign(arr: ByteArray): Signature {
		return sign(ByteArrayInputStream(arr))
	}

	fun signMeta(
		to: Peer,
		my: BigInteger,
		ePass: ByteArray,
		contentKey: ContentKey,
		eMeta: ByteArray
	): Signature {
		return sign(
			buildMetaSignTranscript(
				author = PeerKey(this.key.arr),
				recipient = IdentityKey(to.key.arr),
				my = my,
				ePass = ePass,
				contentKey = contentKey,
				eMeta = eMeta
			)
		)
	}

	fun asPeer(): Peer {
		return Peer(dhPublic, signPublic)
	}

	fun deriveSharedSecretKey(my: BigInteger): ByteArray {
		validateGroupElement(my)
		val mxy = my.modPow(dhSecret, prime)
		return deriveDhSharedKey(mxy, my, dhPublic)
	}

	override fun write(dos: DataOutputStream) {
		dhSecret.write(dos)
		signSecret.write(dos)
	}

	companion object {
		private fun deriveSecretFromSeed(seed: ByteArray, domain: String, byteLength: Int): BigInteger {
			val raw = hkdfSha256(
				ikm = seed,
				salt = "graffiti-v2-id".toByteArray(Charsets.UTF_8),
				info = domain.toByteArray(Charsets.UTF_8),
				length = byteLength
			)
			val range = subgroupOrder - BigInteger.TWO
			return BigInteger(1, raw).mod(range) + BigInteger.TWO
		}

		fun read(dis: DataInputStream): Identity {
			val dhSecret = readBigInteger(dis)
			val signSecret = readBigInteger(dis)
			return Identity(dhSecret, signSecret)
		}
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (javaClass != other?.javaClass) return false
		other as Identity
		return key == other.key
	}

	override fun hashCode(): Int = key.hashCode()

	override fun toString(): String = "Identity: $key"
}
