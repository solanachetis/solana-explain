package io.github.solanachetis.explain

/** The unsigned little-endian integer in the [size] bytes of [bytes] (8 at most) starting at [offset]. */
internal fun littleEndian(bytes: ByteArray, offset: Int, size: Int): ULong =
    (0 until size).fold(0uL) { acc, i -> acc or ((bytes[offset + i].toULong() and 0xFFuL) shl (8 * i)) }

internal fun u64(bytes: ByteArray, offset: Int): ULong = littleEndian(bytes, offset, 8)
