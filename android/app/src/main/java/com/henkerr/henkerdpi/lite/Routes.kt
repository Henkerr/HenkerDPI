package com.henkerr.henkerdpi.lite

/** Which addresses go into the tunnel: the public internet, never the local network. */
object Routes {
    data class Net(val ip: Int, val bits: Int)

    // Printers, casting, routers' own pages and multicast must keep working, and
    // no DPI sits between the phone and any of them.
    val LOCAL = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/3",
    ).map { val (a, b) = it.split("/"); Net(Packets.ip(a), b.toInt()) }

    private fun mask(bits: Int) = if (bits == 0) 0 else -1 shl (32 - bits)
    fun contains(outer: Net, ip: Int) = (ip and mask(outer.bits)) == outer.ip
    fun isLocal(ip: Int) = LOCAL.any { contains(it, ip) }

    /** Everything except [exclude], as the fewest whole prefixes. */
    fun complement(exclude: List<Net>, net: Net = Net(0, 0)): List<Net> {
        if (exclude.any { it.bits <= net.bits && contains(it, net.ip) }) return emptyList()
        val inside = exclude.filter { contains(net, it.ip) }
        if (inside.isEmpty()) return listOf(net)
        val bits = net.bits + 1
        return complement(inside, Net(net.ip, bits)) +
            complement(inside, Net(net.ip or (1 shl (32 - bits)), bits))
    }
}
