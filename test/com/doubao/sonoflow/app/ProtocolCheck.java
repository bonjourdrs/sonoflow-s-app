package com.doubao.sonoflow.app;

import java.util.Arrays;
import java.util.List;

/** 纯 JVM 协议自检（不依赖 Android）：javac -d out src/.../OneMoreProtocol.java test/.../ProtocolCheck.java && java -cp out com.doubao.sonoflow.app.ProtocolCheck */
public final class ProtocolCheck {
    private static int passed = 0;

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("FAIL: " + name);
        passed++;
        System.out.println("ok  " + name);
    }

    private static void eq(String actual, String expected, String name) {
        if (!expected.equals(actual)) throw new AssertionError("FAIL: " + name + "\n  expected " + expected + "\n  actual   " + actual);
        passed++;
        System.out.println("ok  " + name);
    }

    public static void main(String[] args) {
        // 1) 官方样例帧头：110100530046000104（0053 写 10 段 EQ，payload 70 字节，seq=1，xor=04）
        byte[] writeFrame = OneMoreProtocol.encode(OneMoreProtocol.CMD_SET_EQ_PARAMETERS, 1, new byte[70]);
        eq(OneMoreProtocol.hex(Arrays.copyOf(writeFrame, 9)), "110100530046000104", "官方样例帧头 110100530046000104");

        // 2) 0 dB 全段写负载：01 05DC | hz | q（SonoFlow S：gainBValue=1200，raw=1200+ui*5；q=legacy 固定表）
        int[] zero = new int[10];
        Arrays.fill(zero, 60);
        byte[] eqWrite = OneMoreProtocol.buildEqWritePayload(zero);
        check(eqWrite.length == 70, "EQ 写负载长度 70");
        eq(OneMoreProtocol.hex(Arrays.copyOfRange(eqWrite, 0, 7)), "0105dc0044003c", "第 1 段 0dB: gain=1500 hz=68 q=60");
        eq(OneMoreProtocol.hex(Arrays.copyOfRange(eqWrite, 7, 14)), "0105dc01200046", "第 2 段 0dB: gain=1500 hz=288 q=70");
        eq(OneMoreProtocol.hex(Arrays.copyOfRange(eqWrite, 63, 70)), "0105dc33b400c8", "第 10 段 0dB: gain=1500 hz=13236 q=200");

        // 3) 满增益 +3dB（ui=120 → raw=1800）与 -3dB（ui=0 → raw=1200）
        int[] hi = new int[10];
        Arrays.fill(hi, 120);
        eq(OneMoreProtocol.hex(Arrays.copyOfRange(OneMoreProtocol.buildEqWritePayload(hi), 0, 7)), "0107080044003c", "+3dB 第 1 段 raw=1800");
        int[] lo = new int[10];
        eq(OneMoreProtocol.hex(Arrays.copyOfRange(OneMoreProtocol.buildEqWritePayload(lo), 0, 7)), "0104b00044003c", "-3dB 第 1 段 raw=1200");

        // 4) 0054 读负载 = 10 个频点大端 = 官方 buildGetEqPayload 拼接串
        eq(OneMoreProtocol.hex(OneMoreProtocol.buildEqReadPayload()), "0044012002aa064007d00de812c01c18245433b4", "0054 读 EQ 负载");

        // 5) 读回解析往返
        int[] gains = {0, 20, 40, 60, 75, 80, 100, 105, 115, 120};
        int[] parsed = OneMoreProtocol.parseEqRead(OneMoreProtocol.buildEqWritePayload(gains));
        check(parsed != null && Arrays.equals(parsed, gains), "parseEqRead 往返一致");
        check(OneMoreProtocol.parseEqRead(new byte[70]) == null, "全 0 负载视为无效");
        check(OneMoreProtocol.parseEqRead(new byte[20]) == null, "过短负载返回 null");

        // 单段越界容错：仅该段回退 0 dB，其余频段照常解析
        byte[] partial = OneMoreProtocol.buildEqWritePayload(gains);
        partial[1] = 0;
        partial[2] = 0; // 第 1 段 raw=0
        int[] partialParsed = OneMoreProtocol.parseEqRead(partial);
        check(partialParsed != null && partialParsed[0] == 60 && partialParsed[1] == gains[1] && partialParsed[9] == gains[9],
                "单段越界仅该段回退 0dB");

        // 6) FrameParser：标准应答（01 00 头 + 合法 XOR）
        byte[] reply = replyFrame(0x006A, new byte[]{0x0C});
        OneMoreProtocol.FrameParser p = new OneMoreProtocol.FrameParser();
        List<OneMoreProtocol.Frame> fs = p.feed(reply, 0, reply.length);
        check(fs.size() == 1 && fs.get(0).command == 0x006A && fs.get(0).payload[0] == 0x0C, "解析标准应答");

        // 7) 第二字节 01 且 XOR 正确
        byte[] reply2 = replyFrame(0x005F, new byte[]{0x03});
        reply2[1] = 0x01;
        int x = 0;
        for (int i = 0; i < 8; i++) x ^= reply2[i] & 0xFF;
        reply2[8] = (byte) x;
        fs = new OneMoreProtocol.FrameParser().feed(reply2, 0, reply2.length);
        check(fs.size() == 1 && fs.get(0).command == 0x005F && fs.get(0).payload[0] == 0x03, "解析 01 01 头应答");

        // 8) XOR 错但头为 01 01 且命令已知（PairFree 容错）→ 接受
        byte[] badXor = replyFrame(0x006C, new byte[]{0x02});
        badXor[1] = 0x01;
        badXor[8] = (byte) (badXor[8] ^ 0x55);
        fs = new OneMoreProtocol.FrameParser().feed(badXor, 0, badXor.length);
        check(fs.size() == 1 && fs.get(0).command == 0x006C && fs.get(0).payload[0] == 0x02, "XOR 错但已知命令容错");

        // 9) XOR 错且命令未知 → 丢弃
        byte[] badUnknown = replyFrame(0x1234, new byte[]{0x01});
        badUnknown[8] = (byte) (badUnknown[8] ^ 0x55);
        fs = new OneMoreProtocol.FrameParser().feed(badUnknown, 0, badUnknown.length);
        check(fs.isEmpty(), "未知命令且 XOR 错被丢弃");

        // 10) FE 13 字节帧跳过
        byte[] fe = new byte[13];
        fe[0] = (byte) 0xFE;
        byte[] combined = new byte[fe.length + reply.length];
        System.arraycopy(fe, 0, combined, 0, fe.length);
        System.arraycopy(reply, 0, combined, fe.length, reply.length);
        fs = new OneMoreProtocol.FrameParser().feed(combined, 0, combined.length);
        check(fs.size() == 1 && fs.get(0).command == 0x006A, "跳过 FE 13 字节帧");

        // 11) 逐字节喂入
        p = new OneMoreProtocol.FrameParser();
        int total = 0;
        for (byte b : reply) {
            total += p.feed(new byte[]{b}, 0, 1).size();
        }
        check(total == 1, "逐字节拆帧");

        // 12) 前置噪声 + 两帧连包
        byte[] noise = {0x00, 0x77, (byte) 0xAA};
        byte[] two = new byte[noise.length + reply.length + reply2.length];
        System.arraycopy(noise, 0, two, 0, noise.length);
        System.arraycopy(reply, 0, two, noise.length, reply.length);
        System.arraycopy(reply2, 0, two, noise.length + reply.length, reply2.length);
        fs = new OneMoreProtocol.FrameParser().feed(two, 0, two.length);
        check(fs.size() == 2 && fs.get(0).command == 0x006A && fs.get(1).command == 0x005F, "噪声 + 两帧连包");

        // 13) 遥测帧：004E 电量应答（左 0x28=40 → 40%，右 0x25=37 → 40% 取整，版本 01.0A.03）
        byte[] bat = replyFrame(0x004E, new byte[]{0x00, 0x01, 0x0A, 0x03, 0x28, 0x02, 0x0B, 0x04, 0x25, 0x1E});
        fs = new OneMoreProtocol.FrameParser().feed(bat, 0, bat.length);
        check(fs.size() == 1 && fs.get(0).payload.length == 10 && (fs.get(0).payload[4] & 0xFF) == 40, "004E 电量应答解析");

        System.out.println("ALL " + passed + " CHECKS PASSED");
    }

    private static byte[] replyFrame(int cmd, byte[] payload) {
        byte[] f = new byte[9 + payload.length];
        f[0] = 0x01;
        f[1] = 0x00;
        f[2] = (byte) ((cmd >> 8) & 0xFF);
        f[3] = (byte) (cmd & 0xFF);
        f[4] = (byte) ((payload.length >> 8) & 0xFF);
        f[5] = (byte) (payload.length & 0xFF);
        f[6] = 0x00;
        f[7] = 0x01;
        int x = 0;
        for (int i = 0; i < 8; i++) x ^= f[i] & 0xFF;
        f[8] = (byte) x;
        System.arraycopy(payload, 0, f, 9, payload.length);
        return f;
    }
}