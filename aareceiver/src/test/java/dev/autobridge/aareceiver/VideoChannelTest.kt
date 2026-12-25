package dev.autobridge.aareceiver

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoChannelTest {
    private val sent = ArrayList<Pair<Int, ByteArray>>()
    private val units = ArrayList<ByteArray>()
    private val channel = VideoChannel(DisplayRole.CLUSTER, { type, body -> sent += type to body }, {}, { units += it })

    private fun nal(type: Int) = byteArrayOf(0, 0, 0, 1, type.toByte(), 9, 9)
    private fun data(unit: ByteArray) = channel.onMessage(VideoChannel.DATA, ByteArray(8) + unit)
    private fun focuses() = sent.filter { it.first == VideoChannel.FOCUS }.map { ProtoMessage.parse(it.second).int(1) }
    private fun start() {
        channel.onMessage(VideoChannel.SETUP, proto { int(1, 3) })
        channel.onMessage(VideoChannel.START, proto { int(1, 7); int(2, 0) })
    }

    @Test fun `starts at a key frame, which carries the parameter sets`() {
        start()
        channel.onMessage(VideoChannel.CODEC_CONFIG, nal(0x67) + nal(0x68))
        data(nal(0x41))
        data(nal(0x65))
        data(nal(0x41))
        assertEquals(2, units.size)
        assertArrayEquals(nal(0x67) + nal(0x68) + nal(0x65), units[0])
        val acks = sent.filter { it.first == VideoChannel.ACK }
        assertEquals("everything received is acknowledged, shown or not", 4, acks.size)
        assertEquals(7, ProtoMessage.parse(acks[0].second).int(1))
    }

    @Test fun `hidden picture gives focus up and takes it back`() {
        start()
        channel.setWanted(false)
        channel.setWanted(false)
        channel.setWanted(true)
        assertEquals(listOf(1, 2, 1), focuses())
    }

    @Test fun `hidden before setup never asks for the stream`() {
        channel.setWanted(false)
        channel.onMessage(VideoChannel.SETUP, proto { int(1, 3) })
        assertEquals(listOf(2), focuses())
    }

    @Test fun `key frame request cycles focus once, on STOP or after a wait`() {
        start()
        assertTrue(channel.requestKeyFrame(10_000))
        assertFalse("one at a time", channel.requestKeyFrame(10_001))
        channel.onMessage(VideoChannel.STOP, ByteArray(0))
        channel.tick(11_000)
        assertEquals(listOf(1, 2, 1), focuses())
        assertFalse("rate limited", channel.requestKeyFrame(11_500))
        assertTrue(channel.requestKeyFrame(12_100))
        channel.tick(12_200)
        channel.tick(12_700)
        assertEquals(listOf(1, 2, 1, 2, 1), focuses())
    }

    @Test fun `hiding during a key frame request does not bring the stream back`() {
        start()
        channel.requestKeyFrame(10_000)
        channel.setWanted(false)
        channel.onMessage(VideoChannel.STOP, ByteArray(0))
        channel.tick(20_000)
        assertEquals(2, focuses().last())
    }
}
