package io.self.videosaver;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 极简 protobuf 编码器（只写不读），给 x-argus 的负载用。
 *
 * <p>字节级对齐 {@code tr4cex/TikTok-Encryption} 的 {@code ProtoBuf.toBuf()}：
 * 字段按调用顺序写出，varint 的循环条件是 {@code > 0x80}（照搬原实现，不改成 {@code >=}），
 * 否则长度恰好 128 时会出现字节差异、导致签名对不上。
 */
final class ProtoBuf {

    private static final int TYPE_VARINT = 0;
    private static final int TYPE_LEN = 2;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private static void writeVarint(ByteArrayOutputStream o, long v) {
        v &= 0xFFFFFFFFL;
        while (v > 0x80) {
            o.write((int) ((v & 0x7F) | 0x80));
            v >>= 7;
        }
        o.write((int) (v & 0x7F));
    }

    private ProtoBuf key(int idx, int type) {
        writeVarint(out, ((long) idx << 3) | type);
        return this;
    }

    ProtoBuf varint(int idx, long v) {
        key(idx, TYPE_VARINT);
        writeVarint(out, v);
        return this;
    }

    ProtoBuf utf8(int idx, String s) {
        return bytes(idx, s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8));
    }

    ProtoBuf bytes(int idx, byte[] b) {
        key(idx, TYPE_LEN);
        writeVarint(out, b.length);
        out.write(b, 0, b.length);
        return this;
    }

    ProtoBuf message(int idx, ProtoBuf nested) {
        return bytes(idx, nested.toByteArray());
    }

    byte[] toByteArray() {
        return out.toByteArray();
    }
}
