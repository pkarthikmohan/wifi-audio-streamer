package com.example.wifiaudiostreamer;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One complete Opus packet per Ogg page, with no seeking or disk buffering. */
final class OggPages {
    private final OutputStream out;
    private int sequence;
    private final int serial = new java.util.Random().nextInt();

    OggPages(OutputStream out) throws IOException {
        this.out = out;
        ByteBuffer head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        head.put("OpusHead".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
            .put((byte)1).put((byte)2).putShort((short)312).putInt(48000);
        page(head.array(), 0);
        ByteBuffer tags = ByteBuffer.allocate(16);
        tags.put("OpusTags".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        page(tags.array(), 0);
    }

    void page(byte[] data, long samples) throws IOException {
        int segments = data.length / 255 + 1;
        if (segments > 255) throw new IOException("Oversized Opus packet");
        ByteBuffer b = ByteBuffer.allocate(27 + segments + data.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x5367674f).put((byte)0).put((byte)(sequence == 0 ? 2 : 0));
        b.putLong(samples).putInt(serial).putInt(sequence++).putInt(0).put((byte)segments);
        for (int i = 1; i < segments; i++) b.put((byte)255);
        b.put((byte)(data.length % 255)).put(data);
        int crc = 0;
        for (byte v : b.array()) {
            crc ^= v << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
            }
        }
        b.putInt(22, crc);
        out.write(b.array());
    }
}
