package com.wichat.live

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Real TCP sockets on this machine stand in for phones on each other's hotspots. */
class LiveStreamTest {
    private val key = LiveCipher.newKey()
    private val cipher = LiveCipher(key)
    private val relays = CopyOnWriteArrayList<LiveRelay>()

    @After fun closeAll() = relays.forEach { it.close() }

    private fun relay(depth: Int = 0, max: Int = 16, queue: Int = LiveRelay.MAX_QUEUE_BYTES) =
        LiveRelay(cipher, depth, max, queue).also { it.start(); relays += it }

    private inner class Watcher(port: Int, pass: Boolean = false, key: ByteArray = this@LiveStreamTest.key) {
        val got = CopyOnWriteArrayList<LivePacket>()
        val joined = AtomicBoolean()
        val ended = AtomicBoolean()
        @Volatile var failure: Exception? = null
        val client = LiveClient(LiveCipher(key), Socket(InetAddress.getLoopbackAddress(), port))
        val onward = if (pass) relay(depth = 1) else null
        init {
            thread(isDaemon = true) {
                try {
                    client.run({ onward?.audience ?: 0 }, { joined.set(true) }) { sealed, p -> onward?.publish(sealed); got += p }
                    ended.set(true)
                } catch (e: Exception) { failure = e }
            }
        }
        fun video() = got.filter { it.type == LiveType.VIDEO }.map { it.ptsUs }
    }

    private fun eventually(what: String, ms: Long = 10_000, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; Thread.sleep(10) }
    }

    private fun LiveRelay.send(type: LiveType, pts: Long = 0, isKey: Boolean = false, size: Int = 100) =
        publish(cipher.seal(LivePacket(type, isKey, pts, ByteArray(size) { (pts + it).toByte() })))

    @Test
    fun packetsSurviveSealingAndTamperingIsNoticed() {
        val packet = LivePacket(LiveType.VIDEO, true, 123_456, byteArrayOf(1, 2, 3))
        val sealed = cipher.seal(packet)
        val back = cipher.open(sealed)!!
        assertEquals(LiveType.VIDEO, back.type); assertTrue(back.key); assertEquals(123_456, back.ptsUs)
        assertArrayEquals(packet.payload, back.payload)
        for (i in sealed.indices) assertNull("byte $i", cipher.open(sealed.clone().also { it[i] = (it[i] + 1).toByte() }))
        assertNull(LiveCipher(LiveCipher.newKey()).open(sealed))
        assertFalse(cipher.seal(packet).contentEquals(sealed))
    }

    @Test
    fun ticketRoundTripsAndRejectsOtherCodes() {
        val t = LiveTicket("Café & friends 🎥", "AndroidShare_12&=", "p+ss w%rd", true, listOf("192.168.43.1"), 40123, key)
        val back = LiveTicket.parse(t.encode())!!
        assertEquals(t.title, back.title); assertEquals(t.ssid, back.ssid); assertEquals(t.password, back.password)
        assertTrue(back.wpa3); assertEquals(t.hosts, back.hosts); assertEquals(t.port, back.port); assertArrayEquals(key, back.key)
        listOf("https://example.com", "wichat://add?u=a&k=b", "wichat://live?s=a", "", t.encode().replace("o=40123", "o=99999"))
            .forEach { assertNull(it, LiveTicket.parse(it)) }
    }

    @Test
    fun streamReachesSeventyTwoPhonesThroughPhonesThatPassItOn() {
        val root = relay()
        val first = List(8) { Watcher(root.port, pass = true) }
        val second = first.flatMap { f -> List(8) { Watcher(f.onward!!.port) } }
        val all = first + second
        eventually("everyone joined") { all.all { it.joined.get() } }
        root.send(LiveType.INFO); root.send(LiveType.VIDEO_CONFIG); root.send(LiveType.AUDIO_CONFIG)
        // Two seconds of 480p at 25 frames a second, with sound.
        for (i in 0L until 50) {
            root.send(LiveType.VIDEO, i, isKey = i % 25 == 0L, size = 3_500)
            root.send(LiveType.AUDIO, i, size = 150)
            Thread.sleep(10)
        }
        eventually("audience adds up") { root.audience == 72 }
        root.send(LiveType.END)
        eventually("everyone saw the end") { all.all { it.ended.get() } }
        all.forEach { assertEquals((0L until 50).toList(), it.video()) }
        assertTrue(second.all { it.client.depth == 2 })
    }

    @Test
    fun someoneJoiningHalfwayGetsSettingsThenStartsAtAKeyFrame() {
        val root = relay()
        root.send(LiveType.VIDEO_CONFIG, 1); root.send(LiveType.AUDIO_CONFIG, 1); root.send(LiveType.VIDEO, 1, isKey = true)
        val late = Watcher(root.port)
        eventually("joined") { late.joined.get() }
        root.send(LiveType.VIDEO, 2); root.send(LiveType.VIDEO, 3, isKey = true); root.send(LiveType.VIDEO, 4)
        eventually("frames") { late.video().size == 2 }
        assertEquals(listOf(3L, 4L), late.video())
        assertEquals(listOf(LiveType.VIDEO_CONFIG, LiveType.AUDIO_CONFIG), late.got.take(2).map { it.type })
    }

    @Test
    fun aStalledPhoneDoesNotHoldUpTheOthers() {
        val root = relay(queue = 200_000)
        val good = Watcher(root.port)
        // Joins properly, then never reads anything.
        val stalled = Socket().apply { receiveBufferSize = 8_192; connect(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), root.port)) }
        DataOutputStream(stalled.getOutputStream()).apply { write(cipher.hello()); flush() }
        eventually("both joined") { root.direct == 2 }
        root.send(LiveType.VIDEO_CONFIG)
        val start = System.nanoTime()
        for (i in 0L until 300) { root.send(LiveType.VIDEO, i, isKey = i % 25 == 0L, size = 20_000); Thread.sleep(2) }
        assertTrue("publishing must not block", System.nanoTime() - start < 5_000_000_000)
        eventually("good phone has it all") { good.video().lastOrNull() == 299L }
        assertEquals((0L until 300).toList(), good.video())
        assertEquals(0.5, root.takeCongestion(), 0.01)
        eventually("stalled phone is let go", 15_000) { root.direct == 1 }
        stalled.close()
    }

    @Test
    fun afterSkippingVideoResumesOnlyAtAKeyFrame() {
        val root = relay(queue = 60_000)
        val socket = Socket().apply { receiveBufferSize = 8_192; connect(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), root.port)) }
        DataOutputStream(socket.getOutputStream()).apply { write(cipher.hello()); flush() }
        eventually("joined") { root.direct == 1 }
        for (i in 0L until 200) root.send(LiveType.VIDEO, i, isKey = i % 25 == 0L, size = 20_000)
        root.send(LiveType.VIDEO, 200, isKey = true); root.send(LiveType.END)
        val input = java.io.DataInputStream(socket.getInputStream()).apply { readByte(); readByte() }
        val seen = mutableListOf<LivePacket>()
        while (true) { val p = cipher.open(LiveWire.read(input))!!; if (p.type == LiveType.END) break; seen += p }
        assertTrue("something was skipped", seen.size < 201)
        seen.zipWithNext().forEach { (a, b) -> assertTrue("${a.ptsUs} then ${b.ptsUs}", b.key || b.ptsUs == a.ptsUs + 1) }
        assertTrue(root.takeCongestion() > 0)
        socket.close()
    }

    @Test
    fun strangersAndExtraPhonesAreTurnedAway() {
        val root = relay(max = 1)
        val stranger = Watcher(root.port, key = LiveCipher.newKey())
        eventually("stranger refused") { stranger.failure != null }
        assertEquals(0, root.direct)
        val first = Watcher(root.port)
        eventually("first in") { first.joined.get() }
        val second = Watcher(root.port)
        eventually("second refused") { second.failure != null }
        assertTrue(second.failure is LiveFullException)
        first.client.close()
        eventually("slot freed") { root.direct == 0 }
        assertNotNull(Watcher(root.port).also { w -> eventually("third in") { w.joined.get() } })
    }

    @Test
    fun bitrateDropsFastAndRecovers() {
        val control = BitrateControl(700_000)
        assertNull(control.update(0.0))
        assertNull("one weak phone in ten", control.update(0.1))
        assertEquals(490_000, control.update(0.5))
        repeat(20) { control.update(1.0) }
        assertEquals(150_000, control.bitrate)
        repeat(60) { control.update(0.0) }
        assertEquals(700_000, control.bitrate)
    }

    @Test
    fun playbackClockSmoothsJitterAndRecoversFromAStall() {
        val clock = PlaybackClock(300_000)
        assertEquals(1_300_000, clock.arrive(0, 1_000_000))
        assertEquals("late packet, same schedule", 1_340_000.0, clock.arrive(40_000, 1_200_000).toDouble(), 100.0)
        assertEquals("long stall starts over", 5_300_000, clock.arrive(80_000, 5_000_000))
        // A sender whose clock runs 0.01 % slow still has its full safety margin after three hours.
        val slow = PlaybackClock(300_000)
        var margin = 0L
        for (i in 0L..540_000) { val now = i * 20_000; margin = slow.arrive((now * 0.9999).toLong(), now) - now }
        assertEquals(300_000.0, margin.toDouble(), 5_000.0)
    }
}
