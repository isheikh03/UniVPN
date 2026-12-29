package app.univpn.engine.clients

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BlockTest {
    @Test
    fun `taking a network out leaves exactly the rest`() {
        val all = Block.of("0.0.0.0/0").without(Block.of("192.168.1.0/24"))
        assertEquals(24, all.size)
        assertFalse(all.any { it.toString() == "192.168.1.0/24" })
        assertEquals(emptyList(), Block.of("10.1.0.0/16").without(Block.of("10.0.0.0/8")))
        assertEquals(listOf(Block.of("10.1.0.0/16")), Block.of("10.1.0.0/16").without(Block.of("fd00::/8")))
    }
}
