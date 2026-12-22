package io.github.solanachetis.explain

/**
 * Marks what is public only so that the other modules of this library can use it. Apps should not: it can change
 * or disappear in any version.
 */
@RequiresOptIn(message = "Internal to solana-explain: it can change or disappear in any version.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
public annotation class InternalExplainApi
