package r3.io

import java.io.File
import kotlin.math.min

class NaturalStringComparator(
	private val ignoreCase: Boolean = true
) : Comparator<String> {
	override fun compare(a: String, b: String): Int {
		var ia = 0
		var ib = 0
		val lenA = a.length
		val lenB = b.length
		var leadingZeroTieBreak = 0

		while (ia < lenA && ib < lenB) {
			val ca = a[ia]
			val cb = b[ib]
			if (ca in '0'..'9' && cb in '0'..'9') {
				var endA = ia
				while (endA < lenA && a[endA] in '0'..'9') endA++
				var endB = ib
				while (endB < lenB && b[endB] in '0'..'9') endB++

				var nzA = ia
				while (nzA < endA && a[nzA] == '0') nzA++
				var nzB = ib
				while (nzB < endB && b[nzB] == '0') nzB++

				val sigLenA = endA - nzA
				val sigLenB = endB - nzB
				if (sigLenA != sigLenB) return sigLenA.compareTo(sigLenB)

				for (k in 0 until sigLenA) {
					val d = a[nzA + k].compareTo(b[nzB + k])
					if (d != 0) return d
				}

				if (leadingZeroTieBreak == 0) {
					leadingZeroTieBreak = (endA - ia).compareTo(endB - ib)
				}
				ia = endA
				ib = endB
			} else {
				val cmp = compareChars(ca, cb)
				if (cmp != 0) return cmp
				ia++
				ib++
			}
		}

		if (ia != lenA) return 1
		if (ib != lenB) return -1
		return leadingZeroTieBreak
	}

	private fun compareChars(a: Char, b: Char): Int {
		if (a == b) return 0
		if (!ignoreCase) return a.compareTo(b)
		val ua = a.uppercaseChar()
		val ub = b.uppercaseChar()
		if (ua == ub) return 0
		return ua.lowercaseChar().compareTo(ub.lowercaseChar())
	}
}

class NaturalFileComparator(
	private val ignoreCase: Boolean = true
) : Comparator<File> {
	private val naturalStringComparator = NaturalStringComparator(ignoreCase = ignoreCase)

	override fun compare(fa: File, fb: File): Int {
		val nameA = fa.name
		val nameB = fb.name
		if (fa.parent == fb.parent && isSimpleName(nameA) && isSimpleName(nameB)) {
			return naturalStringComparator.compare(nameA, nameB)
		}

		val pa = fa.toPath().toAbsolutePath().normalize()
		val pb = fb.toPath().toAbsolutePath().normalize()

		val rootA = pa.root?.toString()
		val rootB = pb.root?.toString()
		val rootCmp = when {
			rootA == null && rootB == null -> 0
			rootA == null -> -1
			rootB == null -> 1
			else -> naturalStringComparator.compare(rootA, rootB)
		}
		if (rootCmp != 0) return rootCmp

		val countA = pa.nameCount
		val countB = pb.nameCount
		for (i in 0 until min(countA, countB)) {
			val segCmp = naturalStringComparator.compare(pa.getName(i).toString(), pb.getName(i).toString())
			if (segCmp != 0) return segCmp
		}
		return countA.compareTo(countB)
	}

	private fun isSimpleName(name: String): Boolean =
		name.isNotEmpty() && name != "." && name != ".." && !name.contains(':')
}