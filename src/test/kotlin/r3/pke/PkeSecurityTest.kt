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
import javax.crypto.AEADBadTagException

class PkeSecurityTest {

	@Test
	fun testGroupGeneratorOrderIsPrimeOrderSubgroup() {
		assertEquals(BigInteger.TWO, generator)
		assertTrue(isValidGroupElement(generator))
		assertEquals(BigInteger.ONE, generator.modPow(subgroupOrder, prime))
		assertNotEquals(BigInteger.ONE, generator.modPow(BigInteger.ONE, prime))
	}

	@Test
	fun testPassphraseIdentityIsDeterministicAndHasDistinctKeys() {
		val id1 = Identity("correct horse battery staple")
		val id2 = Identity("correct horse battery staple")
		val id3 = Identity("different passphrase")

		assertEquals(id1.key, id2.key)
		assertEquals(id1.dhPublic, id2.dhPublic)
		assertEquals(id1.signPublic, id2.signPublic)
		assertNotEquals(id1.dhSecret, id1.signSecret)
		assertNotEquals(id1.key, id3.key)
	}

	@Test
	fun testSubgroupValidationRejectsInvalidGroupElements() {
		val id = Identity()
		val validPeer = id.asPeer()

		// Non-residues / small subgroup / out-of-range values
		// Note: prime mod 8 == 7, so -1 (prime - 1) has order 2 (not in subgroup q),
		// 0 and 1 are outside [2, p-2], and p-2 or 3 might be quadratic non-residues.
		val invalidValues = listOf(
			BigInteger.ZERO,
			BigInteger.ONE,
			BigInteger.valueOf(-1),
			prime.subtract(BigInteger.ONE),
			prime,
			prime.add(BigInteger.ONE)
		)

		for (bad in invalidValues) {
			assertFalse(isValidGroupElement(bad), "Value $bad must fail subgroup check")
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

		// Find a quadratic non-residue in [2, p-2] (order 2q) and verify it is rejected
		var nonResidue = BigInteger.valueOf(3)
		while (nonResidue.modPow(subgroupOrder, prime) == BigInteger.ONE) {
			nonResidue = nonResidue.add(BigInteger.ONE)
		}
		assertFalse(isValidGroupElement(nonResidue))
		assertThrows(IllegalArgumentException::class.java) {
			Peer(nonResidue, validPeer.signPublic)
		}
		assertThrows(IllegalArgumentException::class.java) {
			id.deriveSharedSecretKey(nonResidue)
		}
	}

	@Test
	fun testPeerKeyBindsBothDhAndSignPublicKeys() {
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

		// Serialization round-trip
		val roundTrip = Peer.read(peerA.serialize().toDataInputStream())
		assertEquals(peerA.key, roundTrip.key)
		assertEquals(peerA.dhPublic, roundTrip.dhPublic)
		assertEquals(peerA.signPublic, roundTrip.signPublic)
	}

	@Test
	fun testSignatureVerificationAndBounds() {
		val id = Identity()
		val peer = id.asPeer()
		val msg = "authenticated payload".toByteArray()
		val sig = id.sign(msg)

		assertTrue(peer.verify(msg, sig))
		assertFalse(peer.verify("tampered payload".toByteArray(), sig))
		assertFalse(peer.verify(msg, Signature(BigInteger.ZERO, sig.s)))
		assertFalse(peer.verify(msg, Signature(BigInteger.valueOf(-5), sig.s)))
		assertFalse(peer.verify(msg, Signature(sig.h, BigInteger.valueOf(-1))))
		assertFalse(peer.verify(msg, Signature(sig.h, subgroupOrder)))
		assertFalse(peer.verify(msg, Signature(sig.h.xor(BigInteger.ONE), sig.s)))
	}

	@Test
	fun testDhKeyExchangeAndAesGcmRoundTrip() {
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

		// Tampered ciphertext or AAD must fail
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

		// Out-of-order delivery within window succeeds
		assertArrayEquals("frame-5".toByteArray(), rx.decrypt(5L, false, blocks[5].third))
		assertArrayEquals("frame-2".toByteArray(), rx.decrypt(2L, false, blocks[2].third))
		assertArrayEquals("frame-0".toByteArray(), rx.decrypt(0L, false, blocks[0].third))
		assertArrayEquals("frame-9".toByteArray(), rx.decrypt(9L, true, blocks[9].third))

		// Replay of already-seen frame fails
		assertThrows(SecurityException::class.java) {
			rx.decrypt(5L, false, blocks[5].third)
		}

		// Tampering with ciphertext or AAD (blockId / last) fails
		val badFrame = blocks[3].third.copyOf()
		badFrame[badFrame.size - 1] = (badFrame[badFrame.size - 1].toInt() xor 0xFF).toByte()
		assertThrows(AEADBadTagException::class.java) {
			rx.decrypt(3L, false, badFrame)
		}
		assertThrows(AEADBadTagException::class.java) {
			rx.decrypt(3L, true, blocks[3].third) // wrong `last` AAD
		}

		// Advance past 1024-entry window and verify old unreceived frame 1 is rejected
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
		// Negative ListWritable size
		val negList = ByteArrayOutputStream().apply {
			DataOutputStream(this).writeInt(-1)
		}.toByteArray()
		assertThrows(Exception::class.java) {
			ListWritable.read(negList.toDataInputStream(), { BlockWritable.read(it) })
		}

		// Oversized ListWritable size
		val hugeList = ByteArrayOutputStream().apply {
			DataOutputStream(this).writeInt(200_000)
		}.toByteArray()
		assertThrows(Exception::class.java) {
			ListWritable.read(hugeList.toDataInputStream(), { BlockWritable.read(it) })
		}

		// Oversized BlockWritable
		val hugeBlock = ByteArrayOutputStream().apply {
			DataOutputStream(this).writeInt(32 * 1024 * 1024)
		}.toByteArray()
		assertThrows(Exception::class.java) {
			BlockWritable.read(hugeBlock.toDataInputStream())
		}

		// Negative BigIntegerWritable rejected via unsigned decoding / oversized rejected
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
