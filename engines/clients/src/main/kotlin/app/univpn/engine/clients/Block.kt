package app.univpn.engine.clients

import java.math.BigInteger
import java.net.InetAddress

/** A range of addresses that starts at [first] and has [bits] fixed bits of [size]. */
data class Block(val first: BigInteger, val bits: Int, val size: Int) {
    fun contains(other: Block) = size == other.size && bits <= other.bits && other.first.shiftRight(size - bits) == first.shiftRight(size - bits)

    fun halves() = listOf(Block(first, bits + 1, size), Block(first.setBit(size - bits - 1), bits + 1, size))

    fun without(out: Block): List<Block> = when {
        out.contains(this) -> emptyList()
        contains(out) -> halves().flatMap { it.without(out) }
        else -> listOf(this)
    }

    override fun toString(): String {
        val bytes = first.toByteArray().let { b -> ByteArray(size / 8).also { all -> b.takeLast(all.size).toByteArray().let { it.copyInto(all, all.size - it.size) } } }
        return "${InetAddress.getByAddress(bytes).hostAddress}/$bits"
    }

    companion object {
        /** Bits after the fixed ones are ignored, as people often write their own address with the size of the network. */
        fun of(network: String): Block {
            val address = InetAddress.getByName(network.substringBefore('/')).address
            val size = address.size * 8
            val bits = network.substringAfter('/', "$size").toInt()
            return Block(BigInteger(1, address).shiftRight(size - bits).shiftLeft(size - bits), bits, size)
        }
    }
}
