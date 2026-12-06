package r3.pack

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import r3.content.BinaryContent
import r3.source.BinarySource
import r3.source.FileSink
import r3.source.FileSource
import java.io.File
import java.io.IOException

class EncryptedPackTest {

	private fun BinaryContent(text: String, path: String) =
		BinaryContent(text.toByteArray(Charsets.UTF_8), path, path.substringAfterLast('.', ""))

	@Test
	fun testCreateAndOpenRoundTrip(@TempDir tempDir: File) {
		val epackFile = File(tempDir, "archive.epack")
		val largePayload = ByteArray(24 * 1024) { i -> ((i * 31 + 7) and 0xFF).toByte() }
		val items = listOf(
			BinaryContent("Alpha text", "docs/alpha.txt"),
			BinaryContent(largePayload, "media/large.bin", "bin"),
			BinaryContent("Gamma text", "gamma.txt")
		)

		EncryptedPack.create(items, "correct-horse-battery-staple", FileSink(epackFile))
		assertTrue(EncryptedPack.isEncryptedPack(FileSource(epackFile)))

		EncryptedPack.open(FileSource(epackFile), "correct-horse-battery-staple").use { pack ->
			val map = PackMap(pack)
			assertEquals(3, pack.count())
			assertEquals("Alpha text", map["docs/alpha.txt"]?.createInputStream()?.use { it.readBytes().decodeToString() })
			assertArrayEquals(largePayload, map["media/large.bin"]?.createInputStream()?.use { it.readBytes() })
			assertEquals("Gamma text", map["gamma.txt"]?.createInputStream()?.use { it.readBytes().decodeToString() })
		}
	}

	@Test
	fun testAppendRoundTrip(@TempDir tempDir: File) {
		val epackFile = File(tempDir, "append.epack")
		val password = "append-test-password"

		EncryptedPack.create(
			listOf(BinaryContent("First entry", "first.txt")),
			password,
			FileSink(epackFile)
		)
		EncryptedPack.append(
			listOf(
				BinaryContent("Second entry", "sub/second.txt"),
				BinaryContent("Third entry", "third.txt")
			),
			password,
			epackFile
		)

		EncryptedPack.open(FileSource(epackFile), password).use { pack ->
			val map = PackMap(pack)
			assertEquals(3, pack.count())
			assertEquals("First entry", map["first.txt"]?.createInputStream()?.use { it.readBytes().decodeToString() })
			assertEquals("Second entry", map["sub/second.txt"]?.createInputStream()?.use { it.readBytes().decodeToString() })
			assertEquals("Third entry", map["third.txt"]?.createInputStream()?.use { it.readBytes().decodeToString() })
		}
	}

	@Test
	fun testSamePasswordProducesDistinctSaltAndCiphertext(@TempDir tempDir: File) {
		val file1 = File(tempDir, "one.epack")
		val file2 = File(tempDir, "two.epack")
		val password = "reused-password"
		val items = listOf(BinaryContent("Identical payload bytes across both packs", "same.txt"))

		EncryptedPack.create(items, password, FileSink(file1))
		EncryptedPack.create(items, password, FileSink(file2))

		val bytes1 = file1.readBytes()
		val bytes2 = file2.readBytes()
		assertEquals(bytes1.size, bytes2.size)

		// Both have EPK2 magic
		assertTrue(EncryptedPack.isEncryptedPack(BinarySource(bytes1)))
		assertTrue(EncryptedPack.isEncryptedPack(BinarySource(bytes2)))

		// Different per-file 32-byte salt
		assertFalse(bytes1.copyOfRange(12, 44).contentEquals(bytes2.copyOfRange(12, 44)))

		// Different header + completely different payload ciphertext (no two-time pad)
		assertFalse(bytes1.copyOfRange(0, EncryptedPackHeader.HEADER_SIZE)
			.contentEquals(bytes2.copyOfRange(0, EncryptedPackHeader.HEADER_SIZE)))
		assertFalse(bytes1.copyOfRange(EncryptedPackHeader.HEADER_SIZE, bytes1.size)
			.contentEquals(bytes2.copyOfRange(EncryptedPackHeader.HEADER_SIZE, bytes2.size)))
	}

	@Test
	fun testWrongPasswordThrowsInvalidPackPasswordException(@TempDir tempDir: File) {
		val epackFile = File(tempDir, "secret.epack")
		EncryptedPack.create(
			listOf(BinaryContent("Top secret", "secret.txt")),
			"right-password",
			FileSink(epackFile)
		)

		val ex = assertThrows(InvalidPackPasswordException::class.java) {
			EncryptedPack.open(FileSource(epackFile), "wrong-password")
		}
		assertEquals("INVALID_PASSWORD", ex.message)
	}

	@Test
	fun testAppendWithWrongPasswordDoesNotModifyFile(@TempDir tempDir: File) {
		val epackFile = File(tempDir, "protected.epack")
		EncryptedPack.create(
			listOf(BinaryContent("Initial", "init.txt")),
			"right-password",
			FileSink(epackFile)
		)
		val originalBytes = epackFile.readBytes()

		val ex = assertThrows(InvalidPackPasswordException::class.java) {
			EncryptedPack.append(
				listOf(BinaryContent("Unauthorized", "unauth.txt")),
				"wrong-password",
				epackFile
			)
		}
		assertEquals("INVALID_PASSWORD", ex.message)
		assertArrayEquals(originalBytes, epackFile.readBytes())
	}

	@Test
	fun testHeaderTamperingDetected(@TempDir tempDir: File) {
		val epackFile = File(tempDir, "tamper.epack")
		val password = "tamper-password"
		EncryptedPack.create(
			listOf(BinaryContent("Integrity checked", "data.txt")),
			password,
			FileSink(epackFile)
		)
		val original = epackFile.readBytes()

		// Flip LSB of iterations (210_000 -> 210_001, still within valid bounds, must fail GCM AAD check)
		val badIterations = original.clone().also { it[11] = (it[11].toInt() xor 0x01).toByte() }
		assertThrows(InvalidPackPasswordException::class.java) {
			EncryptedPack.open(BinarySource(badIterations), password)
		}

		// Flip byte in salt (also bound via AAD and KDF)
		val badSalt = original.clone().also { it[12] = (it[12].toInt() xor 0xFF).toByte() }
		assertThrows(InvalidPackPasswordException::class.java) {
			EncryptedPack.open(BinarySource(badSalt), password)
		}

		// Flip byte in GCM nonce
		val badNonce = original.clone().also { it[44] = (it[44].toInt() xor 0xFF).toByte() }
		assertThrows(InvalidPackPasswordException::class.java) {
			EncryptedPack.open(BinarySource(badNonce), password)
		}

		// Flip byte in wrapped CEK ciphertext and tag
		val badWrapped = original.clone().also { it[60] = (it[60].toInt() xor 0xFF).toByte() }
		assertThrows(InvalidPackPasswordException::class.java) {
			EncryptedPack.open(BinarySource(badWrapped), password)
		}
		val badTag = original.clone().also { it[100] = (it[100].toInt() xor 0xFF).toByte() }
		assertThrows(InvalidPackPasswordException::class.java) {
			EncryptedPack.open(BinarySource(badTag), password)
		}
	}

	@Test
	fun testInvalidIterationBoundsAndMagicRejected(@TempDir tempDir: File) {
		val epackFile = File(tempDir, "bounds.epack")
		EncryptedPack.create(
			listOf(BinaryContent("Bounds", "b.txt")),
			"bounds-pass",
			FileSink(epackFile)
		)
		val valid = epackFile.readBytes()

		// Iterations = 1 (below MIN_ITERATIONS)
		val tooLow = valid.clone().also {
			it[8] = 0; it[9] = 0; it[10] = 0; it[11] = 1
		}
		assertThrows(IOException::class.java) {
			EncryptedPack.open(BinarySource(tooLow), "bounds-pass")
		}

		// Iterations = 100_000_000 (above MAX_ITERATIONS)
		val tooHigh = valid.clone().also {
			it[8] = 0x05; it[9] = 0xF5.toByte(); it[10] = 0xE1.toByte(); it[11] = 0x00
		}
		assertThrows(IOException::class.java) {
			EncryptedPack.open(BinarySource(tooHigh), "bounds-pass")
		}

		// Non-EPK2 legacy / random bytes
		val nonEpk2 = ByteArray(256) { 0x42 }
		assertFalse(EncryptedPack.isEncryptedPack(BinarySource(nonEpk2)))
		assertThrows(IOException::class.java) {
			EncryptedPack.open(BinarySource(nonEpk2), "bounds-pass")
		}

		// Truncated file
		assertThrows(IOException::class.java) {
			EncryptedPack.open(BinarySource(valid.copyOf(50)), "bounds-pass")
		}
	}

	@Test
	fun testEmptyPasswordRejected(@TempDir tempDir: File) {
		val epackFile = File(tempDir, "empty.epack")
		val createEx = assertThrows(IllegalArgumentException::class.java) {
			EncryptedPack.create(listOf(BinaryContent("x", "x.txt")), "", FileSink(epackFile))
		}
		assertEquals("PASSWORD_REQUIRED", createEx.message)

		EncryptedPack.create(listOf(BinaryContent("x", "x.txt")), "valid", FileSink(epackFile))
		val openEx = assertThrows(IllegalArgumentException::class.java) {
			EncryptedPack.open(FileSource(epackFile), "")
		}
		assertEquals("PASSWORD_REQUIRED", openEx.message)
	}
}
