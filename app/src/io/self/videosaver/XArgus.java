package io.self.videosaver;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * X-Argus 请求头：抖音最强的一道签名，protobuf 负载 + Simon 加密 + AES-CBC + base64。
 *
 * <p>移植自 {@code tr4cex/TikTok-Encryption} 的 {@code argus.py}。
 * 三段加密依次是：
 * <ol>
 *   <li>protobuf 负载每 16 字节用 Simon(72 轮) 加密；</li>
 *   <li>前面拼 {@code f2f7fcff} ×2、后面拼 {@code 61 6f}，做「前 8 字节异或 + 整体反转」；</li>
 *   <li>再用 AES-CBC 加密，key/iv 都取自 sign_key 的 MD5。</li>
 * </ol>
 * 常量 sign_key / sm3_output 是原实现硬编码的，不可改。
 */
final class XArgus {

    private static final byte[] SIGN_KEY = {
            (byte) 0xac, 0x1a, (byte) 0xda, (byte) 0xae, (byte) 0x95, (byte) 0xa7, (byte) 0xaf, (byte) 0x94,
            (byte) 0xa5, 0x11, 0x4a, (byte) 0xb3, (byte) 0xb3, (byte) 0xa9, 0x7d, (byte) 0xd8,
            0x00, 0x50, (byte) 0xaa, 0x0a, 0x39, 0x31, 0x4c, 0x40,
            0x52, (byte) 0x8c, (byte) 0xae, (byte) 0xc9, 0x52, 0x56, (byte) 0xc2, (byte) 0x8c
    };

    private static final byte[] SM3_OUTPUT = {
            (byte) 0xfc, 0x78, (byte) 0xe0, (byte) 0xa9, 0x65, 0x7a, 0x0c, 0x74,
            (byte) 0x8c, (byte) 0xe5, 0x15, 0x59, (byte) 0x90, 0x3c, (byte) 0xcf, 0x03,
            0x51, 0x0e, 0x51, (byte) 0xd3, (byte) 0xcf, (byte) 0xf2, 0x32, (byte) 0xd7,
            0x13, 0x43, (byte) 0xe8, (byte) 0x8a, 0x32, 0x1c, 0x53, 0x04
    };

    private XArgus() {}

    private static byte[] md5(byte[] d) {
        try {
            return MessageDigest.getInstance("MD5").digest(d);
        } catch (Exception e) {
            throw new RuntimeException("MD5 不可用", e);
        }
    }

    private static byte[] pad16(byte[] data) {
        int pad = 16 - (data.length % 16);
        byte[] out = new byte[data.length + pad];
        System.arraycopy(data, 0, out, 0, data.length);
        for (int i = 0; i < pad; i++) out[data.length + i] = (byte) pad;
        return out;
    }

    private static long readLongLE(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }

    private static void writeLongLE(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) b[off + i] = (byte) (v >>> (8 * i));
    }

    /** 前 8 字节做异或密钥、整体反转（原实现 encrypt_enc_pb）。 */
    private static byte[] xorReverse(byte[] data, int len) {
        byte[] d = new byte[len];
        System.arraycopy(data, 0, d, 0, Math.min(len, data.length));
        byte[] xor = new byte[8];
        System.arraycopy(d, 0, xor, 0, 8);
        for (int i = 8; i < len; i++) d[i] ^= xor[i % 8];
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) out[i] = d[len - 1 - i];
        return out;
    }

    private static byte[] encrypt(byte[] pb) {
        byte[] protobuf = pad16(pb);
        int newLen = protobuf.length;

        long[] keyList = new long[4];
        for (int i = 0; i < 4; i++) keyList[i] = readLongLE(SM3_OUTPUT, i * 8);

        byte[] encPb = new byte[newLen];
        for (int i = 0; i < newLen / 16; i++) {
            long[] pt = {readLongLE(protobuf, i * 16), readLongLE(protobuf, i * 16 + 8)};
            long[] ct = Simon.encrypt(pt, keyList);
            writeLongLE(encPb, i * 16, ct[0]);
            writeLongLE(encPb, i * 16 + 8, ct[1]);
        }

        byte[] prefix = {(byte) 0xf2, (byte) 0xf7, (byte) 0xfc, (byte) 0xff,
                (byte) 0xf2, (byte) 0xf7, (byte) 0xfc, (byte) 0xff};
        byte[] combined = new byte[8 + newLen];
        System.arraycopy(prefix, 0, combined, 0, 8);
        System.arraycopy(encPb, 0, combined, 8, newLen);

        byte[] buf = xorReverse(combined, newLen + 8);

        byte[] head = {(byte) 0xa6, 0x6e, (byte) 0xad, (byte) 0x9f, 0x77, 0x01,
                (byte) 0xd0, 0x0c, 0x18};
        byte[] tail = {0x61, 0x6f};
        byte[] body = new byte[head.length + buf.length + tail.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(buf, 0, body, head.length, buf.length);
        System.arraycopy(tail, 0, body, head.length + buf.length, tail.length);

        byte[] key = md5(slice(SIGN_KEY, 0, 16));
        byte[] iv = md5(slice(SIGN_KEY, 16, 32));

        try {
            Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] enc = c.doFinal(pad16(body));
            // f2 81 只加一次，且在密文外面（原实现：b64encode(b"\xf2\x81" + cipher.encrypt(...))）
            byte[] out = new byte[2 + enc.length];
            out[0] = (byte) 0xf2;
            out[1] = (byte) 0x81;
            System.arraycopy(enc, 0, out, 2, enc.length);
            return Base64.getEncoder().encodeToString(out).getBytes(StandardCharsets.US_ASCII);
        } catch (Exception e) {
            throw new RuntimeException("AES 不可用", e);
        }
    }

    private static byte[] slice(byte[] src, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(src, from, out, 0, to - from);
        return out;
    }

    private static byte[] queryHash(String query) {
        if (query == null || query.isEmpty()) return slice(Sm3.hash(new byte[16]), 0, 6);
        return slice(Sm3.hash(query.getBytes(StandardCharsets.UTF_8)), 0, 6);
    }

    private static byte[] bodyHash(String stubHex) {
        if (stubHex == null || stubHex.isEmpty()) return slice(Sm3.hash(new byte[16]), 0, 6);
        byte[] b = new byte[stubHex.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(stubHex.substring(i * 2, i * 2 + 2), 16);
        }
        return slice(Sm3.hash(b), 0, 6);
    }

    static String sign(String query, String bodyStubHex, long timestamp, int aid,
                       long licenseId, int platform, String deviceId, String versionName,
                       String sdkVersionStr, int sdkVersionInt) {
        ProtoBuf sub15 = new ProtoBuf()
                .varint(1, 1).varint(2, 1).varint(3, 1).varint(7, 3348294860L);
        ProtoBuf sub23 = new ProtoBuf()
                .utf8(1, "NX551J").varint(2, 8196).varint(4, 2162219008L);

        ProtoBuf pb = new ProtoBuf()
                .varint(1, 0x20200929L << 1)          // magic
                .varint(2, 2)                          // version
                .varint(3, new SecureRandom().nextInt(0x7FFFFFFF))  // rand
                .utf8(4, String.valueOf(aid))          // msAppID
                .utf8(5, deviceId)                     // deviceID
                .utf8(6, String.valueOf(licenseId))    // licenseID
                .utf8(7, versionName)                  // appVersion
                .utf8(8, sdkVersionStr)                // sdkVersionStr
                .varint(9, sdkVersionInt)              // sdkVersion
                .bytes(10, new byte[8])                // envcode
                .varint(11, platform)                  // platform
                .varint(12, timestamp << 1)            // createTime
                .bytes(13, bodyHash(bodyStubHex))      // bodyHash
                .bytes(14, queryHash(query))           // queryHash
                .message(15, sub15)                    // 计数
                .utf8(16, deviceId)                    // secDeviceToken
                .utf8(20, "none")                      // pskVersion
                .varint(21, 738)                       // callType
                .message(23, sub23)
                .varint(25, 2);

        return new String(encrypt(pb.toByteArray()), StandardCharsets.US_ASCII);
    }
}
