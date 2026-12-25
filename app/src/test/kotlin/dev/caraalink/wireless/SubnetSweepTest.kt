package dev.caraalink.wireless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SubnetSweepTest {
    private fun addr(s: String) = InetAddress.getByName(s) as Inet4Address

    @Test
    fun listsEveryHostInTheGroupSubnetExceptThePhone() {
        val hosts = SubnetSweep.hosts(addr("192.168.49.1"), 24)
        assertEquals(253, hosts.size)
        assertEquals("192.168.49.2", hosts.first().hostAddress)
        assertEquals("192.168.49.254", hosts.last().hostAddress)
        assertTrue(hosts.none { it == addr("192.168.49.1") })
    }

    @Test
    fun smallerSubnetsAndOutOfRangePrefixes() {
        assertEquals(listOf("10.0.0.2"), SubnetSweep.hosts(addr("10.0.0.1"), 30).map { it.hostAddress })
        assertTrue(SubnetSweep.hosts(addr("192.168.0.1"), 16).isEmpty())
        assertTrue(SubnetSweep.hosts(addr("192.168.0.1"), 31).isEmpty())
    }

    @Test
    fun findsTheListeningHost() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching { server.accept().close() }
        }
        try {
            val found = SubnetSweep.find(listOf(addr("127.0.0.1")), null, server.localPort, 1_000)
            assertEquals("127.0.0.1", found?.hostAddress)
        } finally {
            server.close()
        }
    }

    @Test
    fun returnsNullWhenNothingListens() {
        val free = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = free.localPort
        free.close()
        assertNull(SubnetSweep.find(listOf(addr("127.0.0.1")), null, port, 500))
    }

    @Test
    fun sweepFindsAFakeCarAndTheHelloGetsItsAnswer() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val packets = LinkedBlockingQueue<ByteArray>()
        thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { socket ->
                        socket.soTimeout = 1_000
                        val buf = ByteArray(1024)
                        val n = runCatching { socket.getInputStream().read(buf) }.getOrDefault(-1)
                        if (n > 0) {
                            packets += buf.copyOf(n)
                            val body = "{\"status\":true}".toByteArray()
                            val total = 16 + body.size
                            val reply = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
                                .putInt(0x70000011).putInt(total).putInt(0x70000011 xor total).putInt(0)
                                .put(body).array()
                            socket.getOutputStream().write(reply)
                        }
                    }
                }
            }
        }
        try {
            val found = SubnetSweep.find(listOf(addr("127.0.0.1")), null, server.localPort, 1_000)
            assertEquals("127.0.0.1", found?.hostAddress)
            assertTrue(CarHello.send("127.0.0.1", null, "io.github.alimorgaan.aabridge", server.localPort))
            val sent = packets.poll(2, TimeUnit.SECONDS)
            assertNotNull(sent)
            assertEquals(0x70000010, CarHello.answerCommand(sent!!, sent.size))
            assertTrue(String(sent, 16, sent.size - 16).contains("io.github.alimorgaan.aabridge"))
        } finally {
            server.close()
        }
    }
}
