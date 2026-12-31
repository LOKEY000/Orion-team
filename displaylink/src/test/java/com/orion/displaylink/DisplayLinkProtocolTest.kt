package com.orion.displaylink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayLinkProtocolTest {

    @Test
    fun fragmentAndReassembleHandlesMultiFragmentKeyframeOutOfOrder() {
        val assembler = DisplayLinkProtocol.VideoFrameAssembler(minIdrIntervalMs = 200L)
        val raw = ByteArray(3500) { idx -> (idx * 31 and 0xFF).toByte() }
        val packets = DisplayLinkProtocol.fragmentVideoFrame(
            frameSeq = 1,
            frameBytes = raw,
            flags = DisplayLinkProtocol.FLAG_KEY_FRAME or DisplayLinkProtocol.FLAG_HAS_CONFIG,
            stampMs = 1234,
            maxFragPayload = 1160,
        )
        assertEquals(4, packets.size)

        // Feed out of order (3, 1, 0, then 2)
        val order = listOf(3, 1, 0, 2)
        var assembled: DisplayLinkProtocol.VideoFrameAssembler.AssembledFrame? = null
        for (idx in order) {
            val pkt = packets[idx]
            val hdr = DisplayLinkProtocol.parseHeader(pkt)!!
            val res = assembler.feed(hdr, pkt, 1000L)
            if (res.frame != null) assembled = res.frame
        }

        assertNotNull(assembled)
        assertTrue(assembled!!.keyFrame)
        assertTrue(assembled.hasConfig)
        assertEquals(1234, assembled.stampMs)
        assertArrayEquals(raw, assembled.data)
    }

    @Test
    fun droppedFragmentTransitionsToNeedKeyframeAndThrottlesIdrRequest() {
        val assembler = DisplayLinkProtocol.VideoFrameAssembler(minIdrIntervalMs = 250L)

        // Initial keyframe succeeds
        val key = DisplayLinkProtocol.fragmentVideoFrame(1, ByteArray(100) { 1 }, DisplayLinkProtocol.FLAG_KEY_FRAME, 10, 100)
        val keyHdr = DisplayLinkProtocol.parseHeader(key[0])!!
        assertNotNull(assembler.feed(keyHdr, key[0], 1000L).frame)

        // Frame 2 is split into 2 fragments, only fragment 0 arrives
        val p2 = DisplayLinkProtocol.fragmentVideoFrame(2, ByteArray(150) { 2 }, 0, 20, 100)
        assertEquals(2, p2.size)
        assertNull(assembler.feed(DisplayLinkProtocol.parseHeader(p2[0])!!, p2[0], 1016L).frame)

        // Frame 3 (non-keyframe) arrives -> Frame 2 dropped, requests IDR cleanly, drops non-keyframe until IDR arrives!
        val p3 = DisplayLinkProtocol.fragmentVideoFrame(3, ByteArray(80) { 3 }, 0, 33, 100)
        val res3 = assembler.feed(DisplayLinkProtocol.parseHeader(p3[0])!!, p3[0], 1033L)
        assertNull(res3.frame)
        assertTrue(res3.droppedFrames >= 1)
        assertTrue(res3.requestIdr)

        // Frame 4 (non-keyframe) within 250ms throttle still shouldn't decode or re-spam IDR
        val p4 = DisplayLinkProtocol.fragmentVideoFrame(4, ByteArray(80) { 4 }, 0, 50, 100)
        val res4 = assembler.feed(DisplayLinkProtocol.parseHeader(p4[0])!!, p4[0], 1100L)
        assertNull(res4.frame)
        assertFalse(res4.requestIdr)

        // Frame 5 is a fresh IDR keyframe -> clears gate and decodes immediately!
        val p5Bytes = ByteArray(140) { 5 }
        val p5 = DisplayLinkProtocol.fragmentVideoFrame(5, p5Bytes, DisplayLinkProtocol.FLAG_KEY_FRAME, 66, 200)
        val res5 = assembler.feed(DisplayLinkProtocol.parseHeader(p5[0])!!, p5[0], 1120L)
        assertNotNull(res5.frame)
        assertTrue(res5.frame!!.keyFrame)
        assertArrayEquals(p5Bytes, res5.frame!!.data)
    }

    @Test
    fun touchDiscoverAndHandshakePayloadsRoundTrip() {
        val touchBytes = DisplayLinkProtocol.encodeTouchPayload(DisplayLinkProtocol.TOUCH_MOVE, 0.25f, 1.5f)
        val touchPkt = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_TOUCH, payload = touchBytes)
        val touchHdr = DisplayLinkProtocol.parseHeader(touchPkt)!!
        val touchDecoded = DisplayLinkProtocol.decodeTouchPayload(touchPkt, touchHdr.payloadOffset, touchHdr.payloadLength)!!
        assertEquals(DisplayLinkProtocol.TOUCH_MOVE, touchDecoded.action)
        assertEquals(0.25f, touchDecoded.xNorm, 0.001f)
        assertEquals(1.0f, touchDecoded.yNorm, 0.001f)

        val beacon = DisplayLinkProtocol.encodeDiscoverBeacon(
            id = "host1",
            name = "vivo V2321",
            game = "TASM2",
            port = 47984,
            width = 960,
            height = 540,
            fps = 60,
            pinRequired = true,
            audio = true,
        )
        val beaconPkt = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_DISCOVER_BEACON, payload = beacon)
        val bHdr = DisplayLinkProtocol.parseHeader(beaconPkt)!!
        val host = DisplayLinkProtocol.decodeDiscoverBeacon("192.168.43.1", beaconPkt, bHdr.payloadOffset, bHdr.payloadLength, 5000L)!!
        assertEquals("host1", host.id)
        assertEquals("192.168.43.1", host.address)
        assertEquals("TASM2", host.game)
        assertTrue(host.pinRequired)
        assertTrue(host.audio)
    }

    @Test
    fun gamepadPayloadRoundTripsButtonsSticksAndTriggers() {
        val raw = DisplayLinkProtocol.encodeGamepadPayload(
            buttons = (1 shl 0 or 1 shl 3 or 1 shl 7).toShort(),
            dpadMask = (DisplayLinkProtocol.DPAD_UP_BIT or DisplayLinkProtocol.DPAD_RIGHT_BIT).toByte(),
            lx = -0.85f,
            ly = 0.50f,
            rx = 1.25f,
            ry = -1.4f,
            lt = 0.65f,
            rt = 1.0f,
        )
        assertEquals(13, raw.size)
        val pkt = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_GAMEPAD, payload = raw)
        val hdr = DisplayLinkProtocol.parseHeader(pkt)!!
        val dec = DisplayLinkProtocol.decodeGamepadPayload(pkt, hdr.payloadOffset, hdr.payloadLength)!!
        assertEquals((1 shl 0 or 1 shl 3 or 1 shl 7).toShort(), dec.buttons)
        assertEquals((DisplayLinkProtocol.DPAD_UP_BIT or DisplayLinkProtocol.DPAD_RIGHT_BIT).toByte(), dec.dpadMask)
        assertEquals(-0.85f, dec.lx, 0.01f)
        assertEquals(0.50f, dec.ly, 0.01f)
        assertEquals(1.0f, dec.rx, 0.01f)
        assertEquals(-1.0f, dec.ry, 0.01f)
        assertEquals(0.65f, dec.lt, 0.02f)
        assertEquals(1.0f, dec.rt, 0.02f)
    }

    @Test
    fun streamFramingAndPingDropsRoundTrip() {
        val pingBytes = DisplayLinkProtocol.encodePingWithDrops(987654321L, 7)
        val pingPkt = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_PING, payload = pingBytes)
        val bOut = java.io.ByteArrayOutputStream()
        DisplayLinkProtocol.writeStreamFrame(bOut, pingPkt)

        val readPkt = DisplayLinkProtocol.readStreamFrame(java.io.ByteArrayInputStream(bOut.toByteArray()))!!
        val hdr = DisplayLinkProtocol.parseHeader(readPkt)!!
        assertEquals(DisplayLinkProtocol.TYPE_PING, hdr.type)
        val metrics = DisplayLinkProtocol.decodePingMetrics(readPkt, hdr.payloadOffset, hdr.payloadLength)!!
        assertEquals(987654321L, metrics.first)
        assertEquals(7, metrics.second)
    }

    @Test
    fun alignedStreamDimensionsProduceExactStandardAndUltrawideSizes() {
        val hd = DisplayLinkProtocol.computeAlignedStreamSize(1920, 1080, 720, 1728)
        assertEquals(1280, hd.first)
        assertEquals(720, hd.second)

        val uw720 = DisplayLinkProtocol.computeAlignedStreamSize(2400, 1080, 720, 1728)
        assertEquals(1600, uw720.first)
        assertEquals(720, uw720.second)

        val fhd169 = DisplayLinkProtocol.computeAlignedStreamSize(1920, 1080, 1080, 2560)
        assertEquals(1920, fhd169.first)
        assertEquals(1080, fhd169.second)

        val uw1080 = DisplayLinkProtocol.computeAlignedStreamSize(2400, 1080, 1080, 2560)
        assertEquals(2400, uw1080.first)
        assertEquals(1080, uw1080.second)

        val fast = DisplayLinkProtocol.computeAlignedStreamSize(1920, 1080, 544, 1280)
        assertEquals(960, fast.first)
        assertEquals(544, fast.second)
        assertEquals(0, fast.first % 16)
        assertEquals(0, fast.second % 16)

        val ultraWide544 = DisplayLinkProtocol.computeAlignedStreamSize(2400, 1080, 544, 1280)
        assertEquals(1216, ultraWide544.first)
        assertEquals(544, ultraWide544.second)
        assertEquals(0, ultraWide544.first % 16)
        assertEquals(0, ultraWide544.second % 16)
    }
}
