package com.doubao.sonoflow.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** HeyMelody 协议纯 JVM 自检（不依赖 Android）：javac -d out src/.../HeyMelodyProtocol.java test/.../HeyMelodyProtocolCheck.java && java -cp out com.doubao.sonoflow.app.HeyMelodyProtocolCheck */
public final class HeyMelodyProtocolCheck {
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

    private static String hx(byte[] b) {
        return HeyMelodyProtocol.hex(b).replace(" ", "").toLowerCase(Locale.ROOT);
    }

    private static byte[] bytes(int... vals) {
        byte[] b = new byte[vals.length];
        for (int i = 0; i < vals.length; i++) b[i] = (byte) vals[i];
        return b;
    }

    private static void putIntLe(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static byte[] outer(int bodyLen, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(HeyMelodyProtocol.SYNC);
        if (bodyLen < 0x80) out.write(bodyLen);
        else { out.write((bodyLen & 0x7F) | 0x80); out.write((bodyLen >> 7) & 0x7F); }
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        // 1) 构造负载
        eq(hx(HeyMelodyProtocol.queryAnc()), "0101", "0x010C 查询负载");
        eq(hx(HeyMelodyProtocol.vendorId()), "9a07", "0x0102 厂商 ID 负载");
        eq(hx(HeyMelodyProtocol.setAnc(1)), "010102", "ANC 主模式 1 位图");
        eq(hx(HeyMelodyProtocol.setAnc(4)), "010110", "ANC 深度降噪编号 4");
        eq(hx(HeyMelodyProtocol.setAnc(7)), "010180", "ANC 智能动态编号 7");
        eq(hx(HeyMelodyProtocol.setAnc(8)), "01010001", "ANC 通透编号 8 使用两字节位图");
        eq(hx(HeyMelodyProtocol.queryFeatures()), "0704060c11181b28", "默认功能查询 ID 列表（含佩戴检测与个性化降噪）");
        eq(hx(HeyMelodyProtocol.setFeature(0x18, true)), "1801", "Hi-Res 开");
        eq(hx(HeyMelodyProtocol.setFeature(0x11, false)), "1100", "双设备关");
        eq(hx(HeyMelodyProtocol.setFeature(0x04, true)), "0401", "佩戴检测开");
        eq(hx(HeyMelodyProtocol.setFeature(0x0C, true)), "0c01", "个性化降噪开");
        eq(hx(HeyMelodyProtocol.findEarbuds(true)), "01", "查找耳机开");
        eq(hx(HeyMelodyProtocol.findEarbuds(false)), "00", "查找耳机关");
        eq(hx(HeyMelodyProtocol.setGesture(1, 1, 2, 6)), "0101010206", "写入耳机操控记录");
        eq(hx(HeyMelodyProtocol.setEq(2)), "02", "切换音效预设 2");
        eq(hx(HeyMelodyProtocol.setSpatialMode(2)), "02", "设置空间模式 2");
        eq(hx(HeyMelodyProtocol.registerNotify(new int[]{1, 3, 0xF5})), "020103", "注册通知过滤无效 ID");

        // 2) 单帧编码/解析（含应答命令号）
        byte[] frame = HeyMelodyProtocol.encode(HeyMelodyProtocol.replyCmd(HeyMelodyProtocol.CMD_ANC), 7, bytes(0, 1, 1, 0x10));
        HeyMelodyProtocol.FrameParser parser = new HeyMelodyProtocol.FrameParser();
        List<HeyMelodyProtocol.Frame> fs = parser.feed(frame, 0, frame.length);
        check(fs.size() == 1, "单帧解析 1 帧");
        check(fs.get(0).command == 0x810C, "应答命令号 0x810C");
        check(fs.get(0).seq == 7, "seq 保留");
        eq(hx(fs.get(0).payload), "00010110", "payload 原样");

        // 3) 两字节变长长度（payload 200 字节，body = 207 > 127）
        byte[] big = new byte[200];
        for (int i = 0; i < big.length; i++) big[i] = (byte) i;
        byte[] bigFrame = HeyMelodyProtocol.encode(0x0122, 3, big);
        check((bigFrame[1] & 0x80) != 0 && bigFrame.length > 129, "200B 负载使用两字节长度");
        fs = parser.feed(bigFrame, 0, bigFrame.length);
        check(fs.size() == 1 && fs.get(0).payload.length == 200 && (fs.get(0).payload[199] & 0xFF) == 199, "两字节长度帧解码一致");
        check(fs.get(0).command == 0x0122 && fs.get(0).seq == 3, "两字节长度帧命令号/seq");

        // 4) 逐字节喂入 + 粘连：两个应答帧
        parser = new HeyMelodyProtocol.FrameParser();
        byte[] a = HeyMelodyProtocol.encode(0x8103, 1, bytes(0, 0x10, 0x7C, 0x06));
        byte[] b = HeyMelodyProtocol.encode(0x8105, 2, concat(bytes(0), "1,2,125".getBytes(StandardCharsets.UTF_8)));
        byte[] both = new byte[a.length + b.length];
        System.arraycopy(a, 0, both, 0, a.length);
        System.arraycopy(b, 0, both, a.length, b.length);
        int cnt = 0;
        for (byte v : both) cnt += parser.feed(new byte[]{v}, 0, 1).size();
        check(cnt == 2, "逐字节粘连解析 2 帧");

        // 5) 分片重组：fsn 1/3/2（含 frameCounter 字节）
        byte[] fullPayload = bytes(0, 3, 1, 40, 2, 0x80 | 32, 3, 80);
        byte[] packet = new byte[5 + fullPayload.length];
        packet[0] = (byte) (0x06 & 0xFF); packet[1] = (byte) (0x81); packet[2] = 9;
        packet[3] = (byte) (fullPayload.length & 0xFF); packet[4] = (byte) (fullPayload.length >> 8);
        System.arraycopy(fullPayload, 0, packet, 5, fullPayload.length);
        int partLen = 8;
        byte[] p1 = new byte[3 + partLen];
        System.arraycopy(packet, 0, p1, 3, partLen);
        p1[0] = 0x01; p1[1] = 0; p1[2] = 0;
        int rest = packet.length - partLen;
        byte[] p3 = new byte[3 + rest];
        System.arraycopy(packet, partLen, p3, 3, rest);
        p3[0] = 0x03; p3[1] = 0; p3[2] = 1;
        HeyMelodyProtocol.FrameParser fp = new HeyMelodyProtocol.FrameParser();
        check(fp.feed(outer(p1.length, p1), 0, p1.length + 2).isEmpty(), "首片无输出");
        check(fp.feed(outer(p3.length, p3), 0, p3.length + 2).size() == 1, "非连续分片 1→3 重组");
        // 正确三片 1/2/3
        int aLen = 6, cLen = 6, mLen = packet.length - aLen - cLen;
        byte[] q1 = new byte[3 + aLen], q2 = new byte[3 + mLen], q3 = new byte[3 + cLen];
        System.arraycopy(packet, 0, q1, 3, aLen); q1[0] = 0x01; q2[0] = 0x02; q3[0] = 0x03;
        System.arraycopy(packet, aLen, q2, 3, mLen);
        System.arraycopy(packet, aLen + mLen, q3, 3, cLen);
        fp = new HeyMelodyProtocol.FrameParser();
        byte[] all = new byte[0];
        for (byte[] part : new byte[][]{q1, q2, q3}) {
            byte[] fr = outer(part.length, part);
            byte[] merged = new byte[all.length + fr.length];
            System.arraycopy(all, 0, merged, 0, all.length);
            System.arraycopy(fr, 0, merged, all.length, fr.length);
            all = merged;
        }
        fs = fp.feed(all, 0, all.length);
        check(fs.size() == 1 && fs.get(0).command == 0x8106 && fs.get(0).seq == 9, "三片 1/2/3 重组成功");
        check(fs.get(0).payload.length == fullPayload.length, "分片重组负载长度一致");

        // 6) 固件 payLen 写错（v125 的 0x8114）：按实际剩余字节解析
        byte[] wrongPacket = new byte[]{0x14, (byte) 0x81, 4, (byte) 0xFF, (byte) 0xFF, 0x00, 0x2A, 0x03};
        byte[] wrongFrame = outer(2 + wrongPacket.length, concat(bytes(0, 0), wrongPacket));
        fs = new HeyMelodyProtocol.FrameParser().feed(wrongFrame, 0, wrongFrame.length);
        check(fs.size() == 1 && fs.get(0).command == 0x8114 && hx(fs.get(0).payload).equals("002a03"), "固件错长帧按实际字节解析");

        // 7) 电量
        HeyMelodyProtocol.Battery bat = HeyMelodyProtocol.decodeBattery(bytes(0, 3, 1, 0x28, 2, 0x80 | 32, 3, 80));
        check(bat != null && bat.left == 40 && bat.right == 32 && bat.rightCharging && bat.batteryCase == 80 && !bat.caseCharging, "电量应答解码");
        bat = HeyMelodyProtocol.decodeBatteryPush(bytes(1, 2, 1, 12, 3, 99));
        check(bat != null && bat.left == 12 && bat.right == -1 && bat.batteryCase == 99, "电量推送解码");
        check(HeyMelodyProtocol.decodeBattery(bytes(1)) == null, "失败状态返回 null");

        // 8) 产品 ID / 型号
        eq(HeyMelodyProtocol.decodeProductId(bytes(0, 0x10, 0x7C, 0x06)), "067C10", "Air4 Pro 产品 ID");
        eq(HeyMelodyProtocol.modelName("067C10"), "OPPO Enco Air4 Pro", "PID 映射型号");
        check(HeyMelodyProtocol.modelName("123456").contains("123456"), "未知 PID 保留编号");
        check(HeyMelodyProtocol.looksLikeOppo("OPPO Enco Air4 Pro"), "设备名识别 OPPO");
        check(HeyMelodyProtocol.looksLikeOppo("OnePlus Buds Pro 3"), "设备名识别 OnePlus");
        check(!HeyMelodyProtocol.looksLikeOppo("1MORE SonoFlow S"), "1MORE 不被识别为 OPPO");
        eq(HeyMelodyProtocol.guessModel("OPPO Enco Air4 Pro"), "OPPO Enco Air4 Pro", "设备名猜测型号");
        eq(HeyMelodyProtocol.decodeProductId(bytes(0, 0x12, 0x1C, 0x06)), "061C12", "realme Air 5 Pro 产品 ID");
        eq(HeyMelodyProtocol.modelName("061C12"), "realme Buds Air 5 Pro", "realme PID 映射型号");
        eq(HeyMelodyProtocol.guessModel("realme Buds Air 5 Pro"), "realme Buds Air 5 Pro", "realme 设备名猜测型号");
        check(HeyMelodyProtocol.looksLikeOppo("realme Buds Air 5 Pro"), "设备名识别 realme");
        check(HeyMelodyProtocol.isRealme("061C12", ""), "realme PID 识别");
        check(!HeyMelodyProtocol.isRealme("067C10", "OPPO Enco Air4 Pro"), "OPPO PID 不误判为 realme");
        check(HeyMelodyProtocol.isRealme("", "realme Buds Air 5 Pro"), "PID 未回时按设备名识别 realme");
        check(!HeyMelodyProtocol.isRealme("", "OPPO / realme 耳机"), "App 占位名不误判为 realme");
        check(!HeyMelodyProtocol.isRealme("", "耳机"), "中性占位名不误判为 realme");
        check(!HeyMelodyProtocol.isRealme("", HeyMelodyProtocol.FALLBACK_DEVICE_NAME)
                && !HeyMelodyProtocol.isRealme("", HeyMelodyProtocol.GENERIC_MODEL_NAME),
                "兜底连接名与通用型号串不误判为 realme");
        check(!"realme 耳机".equals(HeyMelodyProtocol.guessModel("OPPO / realme 耳机"))
                && !"realme 耳机".equals(HeyMelodyProtocol.guessModel("耳机"))
                && HeyMelodyProtocol.guessModel(HeyMelodyProtocol.FALLBACK_DEVICE_NAME)
                        .equals(HeyMelodyProtocol.GENERIC_MODEL_NAME)
                && HeyMelodyProtocol.guessModel(HeyMelodyProtocol.GENERIC_MODEL_NAME)
                        .equals(HeyMelodyProtocol.GENERIC_MODEL_NAME),
                "占位名与通用型号串不猜测为 realme 型号");
        check(HeyMelodyProtocol.ancLayoutFor("", "OPPO / realme 耳机").name.equals("oppo")
                && HeyMelodyProtocol.ancLayoutFor("", "耳机").name.equals("oppo"), "占位名使用中性 OPPO 布局");
        check(HeyMelodyProtocol.ancLayoutFor("061C12", "").name.equals("realme"), "realme 使用 realme 降噪布局");
        check(HeyMelodyProtocol.ancLayoutFor("067C10", "").name.equals("oppo"), "OPPO 使用 Air4 Pro 降噪布局");

        HeyMelodyProtocol.AncLayout rl = HeyMelodyProtocol.ANC_LAYOUT_REALME;
        check(rl.mainIndex(0) == 0 && rl.mainIndex(1) == 3 && rl.mainIndex(3) == 1, "realme 主模式位图 关0/降噪深度3/通透1");
        check(rl.subIndex(HeyMelodyProtocol.ANC_SMART) == 5 && rl.subIndex(HeyMelodyProtocol.ANC_DEEP) == 3
                && rl.subIndex(HeyMelodyProtocol.ANC_MEDIUM) == 4
                && rl.subIndex(HeyMelodyProtocol.ANC_LIGHT) == 2, "realme 子档位图 智5/深3/中4/轻2");
        check(rl.listenModeForIndex(0) == 0 && rl.levelForIndex(0) == -1
                && rl.listenModeForIndex(1) == 3
                && rl.listenModeForIndex(2) == 1 && rl.levelForIndex(2) == HeyMelodyProtocol.ANC_LIGHT
                && rl.levelForIndex(3) == HeyMelodyProtocol.ANC_DEEP
                && rl.levelForIndex(4) == HeyMelodyProtocol.ANC_MEDIUM
                && rl.levelForIndex(5) == HeyMelodyProtocol.ANC_SMART, "realme 读回编号映射");
        check(rl.listenModeForIndex(7) == -1, "realme 未知位图编号忽略");
        HeyMelodyProtocol.AncLayout al = HeyMelodyProtocol.ANC_LAYOUT_AIR4_PRO;
        check(al.listenModeForIndex(0) == 0 && al.listenModeForIndex(3) == 0
                && al.listenModeForIndex(2) == 3 && al.listenModeForIndex(8) == 3
                && al.listenModeForIndex(1) == 1 && al.levelForIndex(1) == -1
                && al.levelForIndex(4) == HeyMelodyProtocol.ANC_DEEP, "OPPO Air4 Pro 离线编号映射保持不变");

        // 9) ANC
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 1, 0x10)) == 4, "ANC 查询：深度降噪 4");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 1, 0x80)) == 7, "ANC 查询：智能动态 7");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 1, 0x01)) == 0, "ANC 查询：降噪主模式 0");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 1, 0x04)) == 2, "ANC 查询：通透 2");
        check(HeyMelodyProtocol.decodeAncPush(bytes(3, 2, 5)) == 5, "ANC 推送：中度 5");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(1, 0)) == -1, "ANC 失败状态 -1");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 1, 0x01)) == 0 && rl.listenModeForIndex(0) == 0,
                "realme 查询：关闭 0");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 1, 0x08)) == 3 && rl.levelForIndex(3) == HeyMelodyProtocol.ANC_DEEP,
                "realme 查询：深度 3");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 1, 0x20)) == 5 && rl.levelForIndex(5) == HeyMelodyProtocol.ANC_SMART,
                "realme 查询：智能 5");
        check(HeyMelodyProtocol.decodeAncPush(bytes(3, 1, 1, 0x04, 0)) == 2, "realme 推送：轻度 2");
        check(HeyMelodyProtocol.decodeAncPush(bytes(3, 1, 1, 0x10, 0)) == 4, "realme 推送：中度 4");
        check(HeyMelodyProtocol.decodeAncPush(bytes(3, 1, 1, 0x02, 0)) == 1, "realme 推送：通透 1");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 2, 1), rl) == 1, "realme mType=2：通透 1");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 2, 3), rl) == 3, "realme mType=2：深度 3");
        check(HeyMelodyProtocol.decodeAncPush(bytes(3, 2, 1), rl) == 1, "realme mType=2 推送：通透 1");
        check(HeyMelodyProtocol.decodeAncPush(bytes(3, 2, 3), rl) == 3, "realme mType=2 推送：深度 3");
        check(HeyMelodyProtocol.decodeAncIndex(bytes(0, 1, 2, 1)) == -1, "OPPO mType=2 仍拒绝主模式 1");
        check(HeyMelodyProtocol.isSmartLevelPush(bytes(3, 4, 1, 0x08, 0)), "智能动态实时档位推送识别");
        check(!HeyMelodyProtocol.isSmartLevelPush(bytes(3, 1, 1, 0x08, 0)), "普通模式推送不误判为智能实时档位");

        // 10) 功能开关
        Map<Integer, Integer> f = HeyMelodyProtocol.decodeFeatures(bytes(0, 5, 0x11, 1, 0x06, 0, 0x28, 1, 0x18, 1, 0x1B, 0));
        check(f != null && f.size() == 5 && f.get(0x11) == 1 && f.get(0x06) == 0 && f.get(0x28) == 1 && f.get(0x18) == 1 && f.get(0x1B) == 0, "功能开关解码");
        check(HeyMelodyProtocol.decodeFeatures(bytes(1, 0)) == null, "功能查询失败返回 null");

        // 11) 当前 EQ 与 EQ 列表
        check(HeyMelodyProtocol.decodeEqCurrent(bytes(0, 2)) == 2, "当前 EQ 解码");
        check(HeyMelodyProtocol.decodeEqCurrentPush(bytes(0, 1)) == 1, "当前 EQ 推送解码");
        ByteArrayOutputStream list = new ByteArrayOutputStream();
        list.write(2);
        // preset 0: selected, min -3, max 3, id 0, name "均衡"
        byte[] n0 = "均衡".getBytes(StandardCharsets.UTF_8);
        list.write(1); list.write((byte) -3); list.write(3); list.write(0); list.write(n0.length); list.write(n0);
        list.write(2); list.write(0x44); list.write(0); list.write(0); list.write(0x1F); list.write(0); list.write(0);
        // preset 2: not selected, id 2, name "流行"
        byte[] n1 = "流行".getBytes(StandardCharsets.UTF_8);
        list.write(0); list.write((byte) -3); list.write(3); list.write(2); list.write(n1.length); list.write(n1);
        list.write(1); list.write(0x44); list.write(0); list.write(1);
        ByteArrayOutputStream eqPayload = new ByteArrayOutputStream();
        eqPayload.write(0); eqPayload.write(list.toByteArray());
        List<HeyMelodyProtocol.EqPreset> presets = HeyMelodyProtocol.decodeEqPresets(eqPayload.toByteArray());
        check(presets != null && presets.size() == 2, "EQ 列表解析 2 项");
        eq(presets.get(0).name, "均衡", "EQ 预设 0 名称");
        eq(presets.get(1).name, "流行", "EQ 预设 1 名称");
        check(presets.get(0).id == 0 && presets.get(0).selected && presets.get(0).gains.length == 2, "EQ 预设 0 字段");
        check(presets.get(1).id == 2 && !presets.get(1).selected && presets.get(1).gains[0] == 1, "EQ 预设 1 字段");

        // 12) 双设备列表
        ByteArrayOutputStream peers = new ByteArrayOutputStream();
        peers.write(2);
        byte[] nm = "OnePlus 13".getBytes(StandardCharsets.UTF_8);
        peers.write(new byte[]{1, 2, 3, 4, 5, 6});
        peers.write(nm.length + 3); // entryLen
        peers.write(2); // connected state
        peers.write(0x05); // thisDevice + audioActive
        peers.write(nm.length);
        peers.write(nm);
        byte[] nm2 = "PC".getBytes(StandardCharsets.UTF_8);
        peers.write(new byte[]{0, 0, 0, 0, 0, 0}); // zero MAC -> skipped
        peers.write(nm2.length + 3); peers.write(2); peers.write(0); peers.write(nm2.length); peers.write(nm2);
        ByteArrayOutputStream peerPayload = new ByteArrayOutputStream();
        peerPayload.write(0); peerPayload.write(peers.toByteArray());
        List<HeyMelodyProtocol.Peer> plist = HeyMelodyProtocol.decodePeers(peerPayload.toByteArray());
        check(plist != null && plist.size() == 1, "设备列表跳过零 MAC 项");
        eq(plist.get(0).name, "OnePlus 13", "设备名称解码");
        check(plist.get(0).connected && plist.get(0).thisDevice && plist.get(0).audioActive, "设备标志位解码");
        List<HeyMelodyProtocol.Peer> push = HeyMelodyProtocol.decodePeerPush(bytes(6, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        check(push != null, "设备列表推送不崩溃");

        // 13) 版本 / 空间 / 通知能力
        HeyMelodyProtocol.VersionInfo vi = HeyMelodyProtocol.decodeVersion(bytes(0, 2, '1', ',', '2', ',', '1', '2', '5', ',', '3', ',', '0', ',', '1', '.', '0', '.', '0'));
        check(vi != null && "125".equals(vi.earVersion) && vi.summary.contains("1.0.0"), "版本信息解码");
        HeyMelodyProtocol.VersionInfo dup = HeyMelodyProtocol.decodeVersion(bytes(0, 2,
                '1', ',', '2', ',', '1', '2', '5', ',',
                '2', ',', '2', ',', '1', '2', '5'));
        check(dup != null && "125".equals(dup.earVersion), "左右耳同版本不重复拼接斜杠");
        List<HeyMelodyProtocol.GestureRecord> gr = HeyMelodyProtocol.decodeGestures(bytes(0, 2,
                1, 1, 2, 6,
                2, 1, 1, 1));
        check(gr != null && gr.size() == 2 && gr.get(0).deviceType == 1 && gr.get(0).action == 2
                && gr.get(0).fn == 6 && gr.get(1).deviceType == 2 && gr.get(1).fn == 1, "耳机操控表解码");
        check(HeyMelodyProtocol.decodeGestures(bytes(1, 0)) == null, "耳机操控表失败返回 null");
        check(HeyMelodyProtocol.decodeGestures(bytes(0, 2, 1, 1)) == null, "耳机操控表截断返回 null");
        boolean tooLarge = false;
        try {
            HeyMelodyProtocol.encode(0x0122, 1, new byte[2000]);
        } catch (IllegalArgumentException e) {
            tooLarge = true;
        }
        check(tooLarge, "编码超长负载抛异常");
        check(HeyMelodyProtocol.decodeSpatialMode(bytes(0, 2)) == 2, "空间模式解码");
        check(HeyMelodyProtocol.decodeSpatialMode(bytes(0, 9)) == -1, "空间模式越界 -1");
        int[] notify = HeyMelodyProtocol.decodeNotifySupport(bytes(0, 3, 1, 3, 6));
        check(notify != null && notify.length == 3 && notify[0] == 1 && notify[2] == 6, "通知能力解码");

        // 14) hex 工具
        eq(HeyMelodyProtocol.hex(bytes(0xAA, 0x0B, 0xFF)).toLowerCase(Locale.ROOT), "aa 0b ff", "hex 输出");

        System.out.println("ALL OK (" + passed + " checks)");
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
