package dev.caraalink.wireless

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Finds the car when the phone owns the Wi-Fi Direct group and the car doesn't answer mDNS:
 * CarbitLink itself falls back to probing its hello port across the group's subnet.
 */
object SubnetSweep {
    /** Hosts in the subnet around [local], excluding the network, broadcast and [local] itself. */
    fun hosts(local: Inet4Address, prefixLength: Int = 24): List<Inet4Address> {
        if (prefixLength !in 24..30) return emptyList()
        val base = local.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
        val network = base and (-1 shl (32 - prefixLength))
        val size = 1 shl (32 - prefixLength)
        return (1 until size - 1)
            .map { offset -> toAddress(network or offset) }
            .filter { it != local }
    }

    /**
     * Returns the first host that accepts a TCP connection on [port], or null. [shouldStop] lets a
     * closed link or a late mDNS answer abort the sweep between probes.
     */
    fun find(
        hosts: List<Inet4Address>,
        local: Inet4Address?,
        port: Int,
        timeoutMs: Int = 400,
        shouldStop: () -> Boolean = { false },
    ): Inet4Address? {
        if (hosts.isEmpty()) return null
        val found = AtomicReference<Inet4Address?>(null)
        val pool = Executors.newFixedThreadPool(minOf(64, hosts.size)) { r ->
            Thread(r, "subnet-sweep").apply { isDaemon = true }
        }
        try {
            for (addr in hosts) {
                pool.execute {
                    if (found.get() != null || shouldStop()) return@execute
                    try {
                        Socket().use { socket ->
                            if (local != null) socket.bind(InetSocketAddress(local, 0))
                            socket.connect(InetSocketAddress(addr, port), timeoutMs)
                            found.compareAndSet(null, addr)
                        }
                    } catch (_: IOException) {
                    }
                }
            }
            pool.shutdown()
            if (!pool.awaitTermination(30, TimeUnit.SECONDS)) pool.shutdownNow()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            pool.shutdownNow()
        }
        return found.get()
    }

    private fun toAddress(value: Int): Inet4Address =
        InetAddress.getByAddress(
            byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            ),
        ) as Inet4Address
}
