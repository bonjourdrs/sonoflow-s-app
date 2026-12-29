package com.doubao.sonoflow.app;

import java.util.List;

/** 用真机抓到的 SonoFlow S 应答字节验证拆帧：004E 长度字段虚报 000C，实际整帧 19 字节。 */
public class FrameParserCheck {
    static byte[] hex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return b;
    }
    static int fails = 0;
    static void check(boolean ok, String msg) {
        if (!ok) { fails++; System.out.println("FAIL " + msg); } else System.out.println("ok   " + msg);
    }
    public static void main(String[] args) {
        String battery = "0101004e000c00094b00010001280100012800"; // 19B, 长度字段写 12
        String listen  = "0101005f000100053a00";
        String conn    = "0101006c000100046902";
        String dual    = "01010077000100057301";
        String spatial = "01010083000100068400";
        String preset  = "0101006a000100076c0c";
        OneMoreProtocol.FrameParser p = new OneMoreProtocol.FrameParser();
        // 一次性粘连：battery + listen + conn + dual + spatial + preset
        List<OneMoreProtocol.Frame> fs = p.feed(hex(battery + listen + conn + dual + spatial + preset), 0, hex(battery + listen + conn + dual + spatial + preset).length);
        check(fs.size() == 6, "sticky 6 frames parsed, got " + fs.size());
        check(fs.get(0).command == 0x004E && fs.get(0).payload.length == 10, "004E payload 10B");
        check((fs.get(0).payload[4] & 0xFF) == 0x28 && (fs.get(0).payload[8] & 0xFF) == 0x28, "battery left/right = 40%");
        check(fs.get(1).command == 0x005F && (fs.get(1).payload[0] & 0xFF) == 0, "005F listen = 0");
        check(fs.get(2).command == 0x006C && (fs.get(2).payload[0] & 0xFF) == 2, "006C conn = 2 (LDAC)");
        check(fs.get(3).command == 0x0077 && (fs.get(3).payload[0] & 0xFF) == 1, "0077 dual = 1");
        check(fs.get(4).command == 0x0083 && (fs.get(4).payload[0] & 0xFF) == 0, "0083 spatial = 0");
        check(fs.get(5).command == 0x006A && (fs.get(5).payload[0] & 0xFF) == 12, "006A preset = 12");
        // 字节流逐字节喂入
        OneMoreProtocol.FrameParser p2 = new OneMoreProtocol.FrameParser();
        byte[] all = hex(battery + conn);
        int count = 0;
        for (byte b : all) count += p2.feed(new byte[]{b}, 0, 1).size();
        check(count == 2, "byte-by-byte 2 frames, got " + count);
        // 0054 EQ 应答 79 字节
        StringBuilder eq = new StringBuilder("01010054004600081a");
        for (int i = 0; i < 10; i++) eq.append("0105dc").append(String.format("%04x", OneMoreProtocol.EQ_HZ[i])).append(String.format("%04x", OneMoreProtocol.EQ_Q[i]));
        OneMoreProtocol.FrameParser p3 = new OneMoreProtocol.FrameParser();
        fs = p3.feed(hex(eq.toString()), 0, hex(eq.toString()).length);
        check(fs.size() == 1 && fs.get(0).command == 0x0054 && fs.get(0).payload.length == 70, "0054 79B frame/70B payload");
        System.out.println(fails == 0 ? "ALL OK" : (fails + " FAILED"));
        if (fails != 0) System.exit(1);
    }
}
