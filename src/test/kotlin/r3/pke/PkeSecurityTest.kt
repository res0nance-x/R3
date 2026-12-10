package r3.pke

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import r3.encryption.aesGcmDecrypt
import r3.encryption.aesGcmEncrypt
import r3.io.serialize
import r3.io.toDataInputStream
import r3.net.tcp.TransportCipher
import r3.source.BlockWritable
import r3.source.ListWritable
import r3.util.LGMRandomSequence
import r3.util.srnd
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.spec.ECPoint
import javax.crypto.AEADBadTagException

class PkeSecurityTest {

	@Test
	fun testP521GeneratorAndCompressedEncoding() {
		assertTrue(isValidCurvePoint(p521Generator))
		assertEquals(1, p521Spec.cofactor)
		assertEquals(p521Generator, scalarMultiplyG(BigInteger.ONE))

		val encoded = encodeCompressedPoint(p521Generator)
		assertEquals(P521_COMPRESSED_POINT_BYTES, encoded.size)
		assertEquals(p521Generator, decodeCompressedPoint(encoded))
	}

	@Test
	fun testSeedIdentityIsDeterministicAndRejectsShortSeeds() {
		val seedA = ByteArray(32) { i -> (i + 1).toByte() }
		val seedB = ByteArray(32) { i -> (i + 2).toByte() }
		val id1 = Identity(seedA)
		val id2 = Identity(seedA.copyOf())
		val id3 = Identity(seedB)

		assertEquals(id1.key, id2.key)
		assertEquals(id1.dhPublic, id2.dhPublic)
		assertEquals(id1.signPublic, id2.signPublic)
		assertNotEquals(id1.dhSecret, id1.signSecret)
		assertNotEquals(id1.key, id3.key)

		assertThrows(IllegalArgumentException::class.java) {
			Identity(ByteArray(16) { 0x42 })
		}

		val roundTripId = Identity.read(id1.serialize().toDataInputStream())
		assertEquals(id1.key, roundTripId.key)
		assertEquals(id1.dhPublic, roundTripId.dhPublic)
		assertEquals(id1.signPublic, roundTripId.signPublic)
	}

	@Test
	fun testCurveValidationRejectsInvalidPoints() {
		val id = Identity()
		val validPeer = id.asPeer()

		val invalidPoints = listOf(
			ECPoint.POINT_INFINITY,
			ECPoint(BigInteger.ZERO, BigInteger.ZERO),
			ECPoint(BigInteger.ONE, BigInteger.TWO),
			ECPoint(validPeer.dhPublic.affineX, validPeer.dhPublic.affineY.add(BigInteger.ONE).mod(p521Prime)),
			ECPoint(p521Prime, BigInteger.ZERO)
		)

		for (bad in invalidPoints) {
			assertFalse(isValidCurvePoint(bad), "Point $bad must fail curve check")
			assertThrows(IllegalArgumentException::class.java) {
				Peer(bad, validPeer.signPublic)
			}
			assertThrows(IllegalArgumentException::class.java) {
				Peer(validPeer.dhPublic, bad)
			}
			assertThrows(IllegalArgumentException::class.java) {
				id.deriveSharedSecretKey(bad)
			}
		}

		// Find an x-coordinate whose RHS is not a quadratic residue mod p521Prime
		var badX = BigInteger.ONE
		while (true) {
			val compressed = ByteArray(P521_COMPRESSED_POINT_BYTES)
			compressed[0] = 0x02
			val xBytes = badX.toFixedUnsignedBytes(P521_COORDINATE_BYTES)
			System.arraycopy(xBytes, 0, compressed, 1, P521_COORDINATE_BYTES)
			try {
				decodeCompressedPoint(compressed)
				badX = badX.add(BigInteger.ONE)
			} catch (_: IllegalArgumentException) {
				break
			}
		}
	}

	@Test
	fun testPeerKeyBindsBothDhAndSignPublicKeysAndWireSizeIsCompact() {
		val idA = Identity()
		val idB = Identity()
		val peerA = idA.asPeer()
		val peerB = idB.asPeer()

		val mixed1 = Peer(peerA.dhPublic, peerB.signPublic)
		val mixed2 = Peer(peerB.dhPublic, peerA.signPublic)

		assertNotEquals(peerA.key, mixed1.key)
		assertNotEquals(peerA.key, mixed2.key)
		assertNotEquals(peerB.key, mixed1.key)
		assertNotEquals(mixed1.key, mixed2.key)

		val serialized = peerA.serialize()
		assertEquals(1 + P521_COMPRESSED_POINT_BYTES * 2, serialized.size) // 135 bytes

		val roundTrip = Peer.read(serialized.toDataInputStream())
		assertEquals(peerA.key, roundTrip.key)
		assertEquals(peerA.dhPublic, roundTrip.dhPublic)
		assertEquals(peerA.signPublic, roundTrip.signPublic)
	}

	@Test
	fun testSignatureVerificationBoundsAndCompactSize() {
		val id = Identity()
		val peer = id.asPeer()
		val msg = "authenticated payload".toByteArray()
		val sig = id.sign(msg)

		assertEquals(P521_SIGNATURE_BYTES, sig.bytes.size)
		assertEquals(1 + P521_SIGNATURE_BYTES, sig.serialize().size) // 133 bytes
		val sigRoundTrip = Signature.read(sig.serialize().toDataInputStream())
		assertEquals(sig, sigRoundTrip)

		assertTrue(peer.verify(msg, sigRoundTrip))
		assertFalse(peer.verify("tampered payload".toByteArray(), sigRoundTrip))

		// Zero r or s rejected
		val zeroR = sig.bytes.clone().also { java.util.Arrays.fill(it, 0, P521_COORDINATE_BYTES, 0) }
		val zeroS = sig.bytes.clone().also { java.util.Arrays.fill(it, P521_COORDINATE_BYTES, P521_SIGNATURE_BYTES, 0) }
		assertFalse(peer.verify(msg, Signature(zeroR)))
		assertFalse(peer.verify(msg, Signature(zeroS)))

		// Out-of-range r >= p521Order rejected
		val orderBytes = p521Order.toFixedUnsignedBytes(P521_COORDINATE_BYTES)
		val badR = sig.bytes.clone().also { System.arraycopy(orderBytes, 0, it, 0, P521_COORDINATE_BYTES) }
		assertFalse(peer.verify(msg, Signature(badR)))

		// Bit flip rejected
		val flipped = sig.bytes.clone().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
		assertFalse(peer.verify(msg, Signature(flipped)))
	}

	@Test
	fun testEcdhKeyExchangeAndAesGcmRoundTrip() {
		val alice = Identity()
		val bob = Identity()
		val bobPeer = bob.asPeer()

		val (my, senderKey) = bobPeer.createShared()
		val receiverKey = bob.deriveSharedSecretKey(my)
		assertArrayEquals(senderKey, receiverKey)

		val aad = alice.key.arr + bob.key.arr
		val plaintext = "Secret AEAD payload".toByteArray()
		val ct = aesGcmEncrypt(senderKey, plaintext, aad)
		assertArrayEquals(plaintext, aesGcmDecrypt(receiverKey, ct, aad))

		val tamperedCt = ct.copyOf()
		tamperedCt[tamperedCt.size - 1] = (tamperedCt[tamperedCt.size - 1].toInt() xor 1).toByte()
		assertThrows(AEADBadTagException::class.java) {
			aesGcmDecrypt(receiverKey, tamperedCt, aad)
		}
		assertThrows(AEADBadTagException::class.java) {
			aesGcmDecrypt(receiverKey, ct, "wrong-aad".toByteArray())
		}
	}

	@Test
	fun testTransportCipherRoundTripTamperReplayAndWindow() {
		val key = srnd.getByteArray(32)
		val tx = TransportCipher(key)
		val rx = TransportCipher(key)

		val blocks = (0 until 10).map { idx ->
			val pt = "frame-$idx".toByteArray()
			val enc = tx.encrypt(idx.toLong(), idx == 9, pt)
			Triple(idx.toLong(), idx == 9, enc)
		}

		assertArrayEquals("frame-5".toByteArray(), rx.decrypt(5L, false, blocks[5].third))
		assertArrayEquals("frame-2".toByteArray(), rx.decrypt(2L, false, blocks[2].third))
		assertArrayEquals("frame-0".toByteArray(), rx.decrypt(0L, false, blocks[0].third))
		assertArrayEquals("frame-9".toByteArray(), rx.decrypt(9L, true, blocks[9].third))

		assertThrows(SecurityException::class.java) {
			rx.decrypt(5L, false, blocks[5].third)
		}

		val badFrame = blocks[3].third.copyOf()
		badFrame[badFrame.size - 1] = (badFrame[badFrame.size - 1].toInt() xor 0xFF).toByte()
		assertThrows(AEADBadTagException::class.java) {
			rx.decrypt(3L, false, badFrame)
		}
		assertThrows(AEADBadTagException::class.java) {
			rx.decrypt(3L, true, blocks[3].third)
		}

		for (i in 10..1100) {
			val enc = tx.encrypt(i.toLong(), false, "m-$i".toByteArray())
			if (i == 1100) {
				assertArrayEquals("m-1100".toByteArray(), rx.decrypt(i.toLong(), false, enc))
			}
		}
		assertThrows(SecurityException::class.java) {
			rx.decrypt(1L, false, blocks[1].third)
		}
	}

	@Test
	fun testDeserializationRejectsNegativeAndOversizedCounts() {
		val negList = ByteArrayOutputStream().apply {
			DataOutputStream(this).writeInt(-1)
		}.toByteArray()
		assertThrows(Exception::class.java) {
			ListWritable.read(negList.toDataInputStream(), { BlockWritable.read(it) })
		}

		val hugeList = ByteArrayOutputStream().apply {
			DataOutputStream(this).writeInt(200_000)
		}.toByteArray()
		assertThrows(Exception::class.java) {
			ListWritable.read(hugeList.toDataInputStream(), { BlockWritable.read(it) })
		}

		val hugeBlock = ByteArrayOutputStream().apply {
			DataOutputStream(this).writeInt(32 * 1024 * 1024)
		}.toByteArray()
		assertThrows(Exception::class.java) {
			BlockWritable.read(hugeBlock.toDataInputStream())
		}

		val hugeBigInt = ByteArrayOutputStream().apply {
			DataOutputStream(this).writeInt(2048)
		}.toByteArray()
		assertThrows(Exception::class.java) {
			BigIntegerWritable.read(hugeBigInt.toDataInputStream())
		}
	}

	@Test
	fun testLgmRandomSequenceGetStringHandlesLongStrings() {
		val rng = LGMRandomSequence("avatar-seed".toByteArray())
		val s1 = rng.getString(5)
		val s2 = rng.getString(100)
		assertEquals(5, s1.length)
		assertEquals(100, s2.length)
	}
}
