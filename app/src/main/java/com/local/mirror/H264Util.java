package com.local.mirror;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class H264Util {

    public static byte[] toBytes(ByteBuffer bb) {
        if (bb == null) return null;
        ByteBuffer d = bb.duplicate();
        byte[] out = new byte[d.remaining()];
        d.get(out);
        return out;
    }

    public static List<byte[]> splitNals(byte[] data, int offset, int len) {
        List<byte[]> res = new ArrayList<>();
        int end = offset + len;
        int i = offset;
        int start = -1;
        while (i < end - 3) {
            if (data[i] == 0 && data[i + 1] == 0 &&
                    (data[i + 2] == 1 || (data[i + 2] == 0 && data[i + 3] == 1))) {
                int scLen = data[i + 2] == 1 ? 3 : 4;
                if (start >= 0 && i > start) {
                    byte[] nal = new byte[i - start];
                    System.arraycopy(data, start, nal, 0, nal.length);
                    res.add(nal);
                }
                start = i;
                i += scLen;
            } else {
                i++;
            }
        }
        if (start >= 0 && end > start) {
            byte[] nal = new byte[end - start];
            System.arraycopy(data, start, nal, 0, nal.length);
            res.add(nal);
        }
        return res;
    }

    public static int nalType(byte[] nal) {
        if (nal == null) return -1;
        int pos;
        if (nal.length >= 4 && nal[0] == 0 && nal[1] == 0 && nal[2] == 0 && nal[3] == 1) {
            pos = 4;
        } else if (nal.length >= 3 && nal[0] == 0 && nal[1] == 0 && nal[2] == 1) {
            pos = 3;
        } else {
            return -1;
        }
        if (pos >= nal.length) return -1;
        return nal[pos] & 0x1F;
    }

    public static String readLineRaw(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = is.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 256) break;
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    // ===== 对话2 追加的三个方法 =====

    public static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    public static byte[] fromHex(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }
}
