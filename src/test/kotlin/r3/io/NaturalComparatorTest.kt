package r3.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class NaturalComparatorTest {

	@Test
	fun testNumericOrdering() {
		val cmp = NaturalStringComparator()
		val input = listOf("photo 11.jpg", "photo 2.jpg", "photo 1.jpg", "photo 10.jpg", "photo 20.jpg")
		val expected = listOf("photo 1.jpg", "photo 2.jpg", "photo 10.jpg", "photo 11.jpg", "photo 20.jpg")
		assertEquals(expected, input.sortedWith(cmp))
	}

	@Test
	fun testDoesNotCrashOnPunctuationVsDigits() {
		val cmp = NaturalStringComparator()
		val input = listOf("1.txt", ".gitignore", " foo", "-bar", "(copy)", "2.txt", "10.txt", "!readme")
		val sorted = input.sortedWith(cmp)
		assertEquals(
			listOf(" foo", "!readme", "(copy)", "-bar", ".gitignore", "1.txt", "2.txt", "10.txt"),
			sorted
		)
	}

	@Test
	fun testEmptyStrings() {
		val cmp = NaturalStringComparator()
		assertEquals(0, cmp.compare("", ""))
		assertTrue(cmp.compare("", "a") < 0)
		assertTrue(cmp.compare("a", "") > 0)
		assertTrue(cmp.compare("", "1") < 0)
		assertTrue(cmp.compare("1", "") > 0)
	}

	@Test
	fun testCaseInsensitiveByDefault() {
		val cmp = NaturalStringComparator()
		val input = listOf("gamma", "Alpha", "beta", "photo 10", "Photo 2", "PHOTO 1")
		val expected = listOf("Alpha", "beta", "gamma", "PHOTO 1", "Photo 2", "photo 10")
		assertEquals(expected, input.sortedWith(cmp))
		assertEquals(0, cmp.compare("alpha", "ALPHA"))
	}

	@Test
	fun testCaseSensitiveOption() {
		val cmp = NaturalStringComparator(ignoreCase = false)
		val input = listOf("gamma", "Alpha", "beta")
		assertEquals(listOf("Alpha", "beta", "gamma"), input.sortedWith(cmp))
		assertTrue(cmp.compare("Alpha", "alpha") < 0)
	}

	@Test
	fun testLeadingZerosConsistentAndDeferred() {
		val cmp = NaturalStringComparator()
		assertEquals(listOf("0", "00", "000", "1"), listOf("000", "1", "0", "00").sortedWith(cmp))
		assertEquals(listOf("7", "07", "007"), listOf("007", "7", "07").sortedWith(cmp))
		assertEquals(
			listOf("photo 01 a.jpg", "photo 1 b.jpg"),
			listOf("photo 1 b.jpg", "photo 01 a.jpg").sortedWith(cmp)
		)
		assertTrue(cmp.compare("photo 1", "photo 01") < 0)
		assertTrue(cmp.compare("photo 01", "photo 1 extra") < 0)
	}

	@Test
	fun testHugeNumbersWithoutOverflow() {
		val cmp = NaturalStringComparator()
		val a = "99999999999999999999999999999999"
		val b = "100000000000000000000000000000000"
		val c = "0099999999999999999999999999999999"
		assertTrue(cmp.compare(a, b) < 0)
		assertTrue(cmp.compare(b, a) > 0)
		assertTrue(cmp.compare(a, c) < 0)
	}

	@Test
	fun testVersionsAndMultipleNumberSegments() {
		val cmp = NaturalStringComparator()
		val input = listOf("v1.10.2", "v1.2.10", "v1.2.2", "v2.0.0", "v1.2.1")
		val expected = listOf("v1.2.1", "v1.2.2", "v1.2.10", "v1.10.2", "v2.0.0")
		assertEquals(expected, input.sortedWith(cmp))
	}

	@Test
	fun testStrictWeakOrderingContract() {
		val cmp = NaturalStringComparator()
		val items = listOf(
			"", " ", ".", "-", "0", "00", "01", "1", "001", "2", "10",
			"a", "A", "a0", "a00", "a1", "a01", "a2", "a10", "a.txt",
			"photo 01", "photo 1", "photo 1 a", "photo 01 b", "photo 2", "photo 11"
		)
		for (x in items) {
			assertEquals(0, cmp.compare(x, x), "Reflexivity failed for '$x'")
			for (y in items) {
				val xy = Integer.signum(cmp.compare(x, y))
				val yx = Integer.signum(cmp.compare(y, x))
				assertEquals(-xy, yx, "Antisymmetry failed for '$x' vs '$y'")
				for (z in items) {
					val yz = Integer.signum(cmp.compare(y, z))
					val xz = Integer.signum(cmp.compare(x, z))
					if (xy <= 0 && yz <= 0) {
						assertTrue(xz <= 0, "Transitivity failed for '$x', '$y', '$z'")
					}
					if (xy == 0 && yz == 0) {
						assertEquals(0, xz, "Equivalence transitivity failed for '$x', '$y', '$z'")
					}
				}
			}
		}
	}

	@Test
	fun testFileComparatorSiblingsAndCaseInsensitive() {
		val cmp = NaturalFileComparator()
		val base = File("testdir")
		val files = listOf(
			File(base, "photo 10.jpg"),
			File(base, "Photo 2.jpg"),
			File(base, "PHOTO 1.jpg"),
			File(base, ".hidden"),
			File(base, "alpha.txt")
		)
		val expected = listOf(".hidden", "alpha.txt", "PHOTO 1.jpg", "Photo 2.jpg", "photo 10.jpg")
		assertEquals(expected, files.sortedWith(cmp).map { it.name })
	}

	@Test
	fun testFileComparatorNormalizesAndAvoidsSeparatorInterleaving() {
		val cmp = NaturalFileComparator()
		val f1 = File("dir/photo-1.jpg")
		val f2 = File("dir/photo/a.jpg")
		val f3 = File("dir/photo_1.jpg")
		// Segment-by-segment: "photo" < "photo-1.jpg" < "photo_1.jpg",
		// whereas raw Windows path strings would interleave photo\a.jpg between '-' and '_'.
		val sorted = listOf(f3, f2, f1).sortedWith(cmp)
		assertEquals(listOf(f2, f1, f3), sorted)

		val normalizedA = File("dir/sub/../file 1.txt")
		val normalizedB = File("dir/./file 1.txt")
		assertEquals(0, cmp.compare(normalizedA, normalizedB))
	}

	@Test
	fun testFileComparatorRelativeVsAbsolute() {
		val cmp = NaturalFileComparator()
		val rel = File("photo 1.jpg")
		val abs = rel.absoluteFile
		assertEquals(0, cmp.compare(rel, abs))
	}
}
