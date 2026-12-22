package io.github.solanachetis.explain.squads

/** Member permissions (bit mask), as in the Squads SDK. */
object Permission {
    const val INITIATE: UByte = 1u
    const val VOTE: UByte = 2u
    const val EXECUTE: UByte = 4u
    const val ALL: UByte = 7u
}
