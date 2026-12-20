package dev.caraalink.aa

import android.content.Context
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class AaSessionProbeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Field 13 is driving_status and status is a required field, so the 0 must be on the wire.
    @Test
    fun `driving status event says unrestricted`() {
        assertArrayEquals(byteArrayOf(0x6A, 0x02, 0x08, 0x00), AaSessionProbe.DRIVING_UNRESTRICTED)
    }

    // A stuck head unit server accepts and never answers; retrying only kept the driver on "Starting".
    @Test
    fun `a server that never answers is given up on after one attempt`() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val accepted = CopyOnWriteArrayList<Socket>()
        Thread { runCatching { while (true) accepted.add(server.accept()) } }.apply { isDaemon = true }.start()
        val aa = File(tmp.root, "aa").apply { mkdirs() }
        listOf("headunit.crt", "headunit.key").forEach { File("src/main/assets/aa/$it").copyTo(File(aa, it)) }
        val context = mock(Context::class.java)
        `when`(context.getExternalFilesDir(null)).thenReturn(tmp.root)
        val gaveUp = CountDownLatch(1)
        val probe = AaSessionProbe(
            context,
            AaSessionProbe.Config(port = server.localPort, versionTimeoutMs = 200, retryDelayMs = 10),
        )
        probe.onGaveUp = { gaveUp.countDown() }

        probe.start()

        assertTrue(gaveUp.await(10, TimeUnit.SECONDS))
        assertEquals(1, accepted.size)
        server.close()
    }
}
