package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import kotlin.test.Test
import kotlin.test.assertEquals

class SmokeTest {
    @Test
    fun publicKeyFromSolanaMobileSdkIs32Bytes() {
        assertEquals(32, SolanaPublicKey(ByteArray(32)).bytes.size)
    }
}
