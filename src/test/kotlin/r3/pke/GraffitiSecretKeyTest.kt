package r3.pke

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import r3.source.BinarySource
import java.io.IOException

class GraffitiSecretKeyTest {

	@Test
	fun testExportAndImportRoundTrip() {
		val id = Identity()
		val gsk = GraffitiSecretKey.export(id, "topic-passphrase-123", label = "Book Club")

		assertTrue(GraffitiSecretKey.isSecretKey(gsk))
		assertTrue(GraffitiSecretKey.isSecretKey(BinarySource(gsk)))
		assertTrue(gsk.size < 256, "GSK should remain compact, got ${gsk.size} bytes")

		val imported = GraffitiSecretKey.import(BinarySource(gsk), "topic-passphrase-123")
		assertEquals(id.key, imported.identity.key)
		assertEquals(id.dhPublic, imported.identity.dhPublic)
		assertEquals(id.signPublic, imported.identity.signPublic)
		assertEquals("Book Club", imported.label)
		assertTrue(imported.createdAt > 0L)
	}

	@Test
	fun testWrongPasswordAndEmptyPasswordRejected() {
		val id = Identity()
		val gsk = GraffitiSecretKey.export(id, "correct-password")

		val wrongEx = assertThrows(InvalidSecretKeyPasswordException::class.java) {
			GraffitiSecretKey.import(gsk, "wrong-password")
		}
		assertEquals("INVALID_PASSWORD", wrongEx.message)

		val emptyExportEx = assertThrows(IllegalArgumentException::class.java) {
			GraffitiSecretKey.export(id, "")
		}
		assertEquals("PASSWORD_REQUIRED", emptyExportEx.message)

		val emptyImportEx = assertThrows(IllegalArgumentException::class.java) {
			GraffitiSecretKey.import(gsk, "")
		}
		assertEquals("PASSWORD_REQUIRED", emptyImportEx.message)
	}

	@Test
	fun testHeaderTamperingAndInvalidBoundsRejected() {
		val id = Identity()
		val gsk = GraffitiSecretKey.export(id, "tamper-test", label = "Team")

		// Flip LSB of iterations (210_000 -> 210_001, caught by GCM AAD)
		val badIter = gsk.clone().also { it[11] = (it[11].toInt() xor 0x01).toByte() }
		assertThrows(InvalidSecretKeyPasswordException::class.java) {
			GraffitiSecretKey.import(badIter, "tamper-test")
		}

		// Flip byte in salt
		val badSalt = gsk.clone().also { it[12] = (it[12].toInt() xor 0xFF).toByte() }
		assertThrows(InvalidSecretKeyPasswordException::class.java) {
			GraffitiSecretKey.import(badSalt, "tamper-test")
		}

		// Flip byte in ciphertext/tag
		val badCt = gsk.clone().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
		assertThrows(InvalidSecretKeyPasswordException::class.java) {
			GraffitiSecretKey.import(badCt, "tamper-test")
		}

		// Out-of-bounds iterations rejected before PBKDF2
		val lowIter = gsk.clone().also { it[8] = 0; it[9] = 0; it[10] = 0; it[11] = 1 }
		assertThrows(IOException::class.java) {
			GraffitiSecretKey.import(lowIter, "tamper-test")
		}

		// Bad magic rejected
		val badMagic = gsk.clone().also { it[0] = 'X'.code.toByte() }
		assertFalse(GraffitiSecretKey.isSecretKey(badMagic))
		assertThrows(IOException::class.java) {
			GraffitiSecretKey.import(badMagic, "tamper-test")
		}
	}

	@Test
	fun testRepeatedExportsUseUniqueSaltAndCiphertext() {
		val id = Identity()
		val gsk1 = GraffitiSecretKey.export(id, "same-password", label = "Alpha")
		val gsk2 = GraffitiSecretKey.export(id, "same-password", label = "Alpha")

		assertEquals(gsk1.size, gsk2.size)
		assertFalse(gsk1.contentEquals(gsk2))
	}
}
