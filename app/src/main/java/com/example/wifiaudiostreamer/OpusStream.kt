package com.example.wifiaudiostreamer

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.Closeable
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Convert 20 ms of stereo PCM at 44.1 kHz to the 48 kHz Android Opus input. */
class OpusStream : Closeable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val pcm = ByteBuffer.allocate(882 * 4).order(ByteOrder.LITTLE_ENDIAN)
    private val info = MediaCodec.BufferInfo()
    private var frame = 0L
    private var samples = 0L
    private lateinit var pages: OggPages

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS,48000,2)
            format.setInteger(MediaFormat.KEY_BIT_RATE,96000)
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    fun begin(out: OutputStream) { pages = OggPages(out) }

    fun write(packet: ByteArray) {
        var pos = 12
        while (pos < packet.size) {
            val size = minOf(pcm.remaining(),packet.size-pos)
            pcm.put(packet,pos,size)
            pos += size
            if (pcm.hasRemaining()) continue
            val index = codec.dequeueInputBuffer(100000)
            check(index >= 0)
            val dest = checkNotNull(codec.getInputBuffer(index)).order(ByteOrder.LITTLE_ENDIAN)
            dest.clear()
            for (i in 0 until 960) {
                val source = i * 882
                val left = source / 960
                val fraction = source % 960
                for (channel in 0..1) {
                    val a = pcm.getShort(left * 4 + channel * 2).toInt()
                    val b = pcm.getShort(minOf(left+1,881) * 4 + channel * 2).toInt()
                    dest.putShort((a + (b-a)*fraction/960).toShort())
                }
            }
            pcm.clear()
            codec.queueInputBuffer(index,0,3840,frame++ * 20000,0)
            while (true) {
                val output = codec.dequeueOutputBuffer(info,0)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (output < 0) break
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val bytes = ByteArray(info.size)
                        checkNotNull(codec.getOutputBuffer(output)).get(bytes)
                        samples += 960
                        pages.page(bytes,samples)
                    }
                } finally { codec.releaseOutputBuffer(output,false) }
            }
        }
    }

    override fun close() { codec.release() }
}
