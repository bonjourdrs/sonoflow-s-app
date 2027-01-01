package com.doubao.sonoflow.app;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * OPPO / 一加 / realme 耳机（HeyMelody「欢律」经典蓝牙 SPP）协议。
 *
 * 帧格式：AA | length(base-128 varint, body 字节数) | body
 * body：ctrl(1, 低 2 位为分片序号) | reserved(1) | [frameCounter(1) 仅分片]
 *       | cmd(2 LE) | seq(1) | payLen(2 LE) | payload
 * 应答命令号 = 请求命令号 | 0x8000，payload 第 1 字节为状态（00 成功）。
 * 参考：OtoControl（MIT）、EncoDeck、OPPO-Earbuds、heymelody-windows 等公开协议记录。
 */
final class HeyMelodyProtocol {
    static final int SYNC = 0xAA;
    private static final int MAX_BODY = 2000;

    // 请求命令
    static final int CMD_CAPABILITY = 0x0100;
    static final int CMD_VENDOR_ID = 0x0102;
    static final int CMD_PRODUCT_ID = 0x0103;
    static final int CMD_VERSION = 0x0105;
    static final int CMD_BATTERY = 0x0106;
    static final int CMD_GESTURES = 0x0108;
    static final int CMD_ANC = 0x010C;
    static final int CMD_FEATURES = 0x010D;
    static final int CMD_EQ_CURRENT = 0x010F;
    static final int CMD_PEERS = 0x0112;
    static final int CMD_EQ_ALL = 0x0122;
    static final int CMD_SPATIAL = 0x012A;
    static final int CMD_NOTIFY_SUPPORT = 0x0200;
    static final int CMD_REGISTER_NOTIFY = 0x0205;
    static final int CMD_FIND = 0x0400;
    static final int CMD_SET_GESTURE = 0x0401;
    static final int CMD_SET_FEATURE = 0x0403;
    static final int CMD_SET_ANC = 0x0404;
    static final int CMD_SET_EQ = 0x0406;
    static final int CMD_SET_SPATIAL = 0x0422;

    // 推送命令
    static final int CMD_PUSH = 0x0204;
    static final int CMD_PUSH_FEATURE = 0x0503;
    static final int CMD_PUSH_EQ_CURRENT = 0x0504;
    static final int CMD_PUSH_EQ_LIST = 0x0506;
    static final int CMD_PUSH_SPATIAL = 0x0510;

    // 功能开关编号（已按 Air4 Pro 资料核对）
    static final int FEATURE_WEAR_DETECTION = 0x04;   // 佩戴检测 / 自动播放暂停
    static final int FEATURE_GAME_LEGACY = 0x06;
    static final int FEATURE_PERSONAL_NOISE = 0x0C;   // 个性化降噪
    static final int FEATURE_DUAL = 0x11;
    static final int FEATURE_HIRES = 0x18;
    static final int FEATURE_SPATIAL_LEGACY = 0x1B;
    static final int FEATURE_GAME_MAIN = 0x28;
    static final int[] QUERY_FEATURES = {
            FEATURE_WEAR_DETECTION, FEATURE_GAME_LEGACY, FEATURE_PERSONAL_NOISE, FEATURE_DUAL,
            FEATURE_HIRES, FEATURE_SPATIAL_LEGACY, FEATURE_GAME_MAIN
    };

    static final String PID_REALME_BUDS_AIR5_PRO = "061C12";

    // 应用内统一的降噪子档语义值（同时沿用 Air4 Pro 协议的位图索引）。
    // 具体机型写入/解析时通过 AncLayout 映射为各自的 0x0404 协议编号。
    static final int ANC_SMART = 7;          // 智能动态
    static final int ANC_DEEP = 4;           // 深度降噪
    static final int ANC_MEDIUM = 5;         // 中度降噪
    static final int ANC_LIGHT = 6;          // 轻度降噪

    // OPPO Enco Air4 Pro 降噪协议编号（0x0404 位图索引）
    static final int ANC_OFF = 0;            // 0/3 都表示关闭
    static final int ANC_OFF_ALT = 3;
    static final int ANC_ON = 1;             // 降噪主模式
    static final int ANC_TRANSPARENCY = 2;   // 2/8 都表示通透
    static final int ANC_TRANSPARENCY_ALT = 8;

    /**
     * 机型专属的降噪位图布局。
     *
     * OPPO Enco Air4 Pro 与 realme Buds Air 5 Pro 的 0x0404 位图编号完全不同：
     * realme 的 0=关闭、1=通透、2=轻度、3=深度、4=中度、5=智能（同一 wire 位图在 realme
     * 系列上通用；Air5 Pro 没有独立的“普通降噪”位，主「降噪」按钮默认发深度档）。
     */
    static final class AncLayout {
        final String name;
        final int offIndex;
        final int offAltIndex;
        final int ancMainIndex;
        final int transparencyIndex;
        final int transparencyAltIndex;
        final int smartIndex;
        final int deepIndex;
        final int mediumIndex;
        final int lightIndex;

        AncLayout(String name, int offIndex, int offAltIndex, int ancMainIndex,
                  int transparencyIndex, int transparencyAltIndex,
                  int smartIndex, int deepIndex, int mediumIndex, int lightIndex) {
            this.name = name;
            this.offIndex = offIndex;
            this.offAltIndex = offAltIndex;
            this.ancMainIndex = ancMainIndex;
            this.transparencyIndex = transparencyIndex;
            this.transparencyAltIndex = transparencyAltIndex;
            this.smartIndex = smartIndex;
            this.deepIndex = deepIndex;
            this.mediumIndex = mediumIndex;
            this.lightIndex = lightIndex;
        }

        boolean isOff(int idx) {
            return idx == offIndex || (offAltIndex >= 0 && idx == offAltIndex);
        }

        boolean isTransparency(int idx) {
            return idx == transparencyIndex || (transparencyAltIndex >= 0 && idx == transparencyAltIndex);
        }

        /** 主模式按钮对应的协议编号：0 关闭 / 1 降噪 / 3 通透。 */
        int mainIndex(int listenMode) {
            if (listenMode == 0) return offIndex;
            if (listenMode == 1) return ancMainIndex;
            if (listenMode == 3) return transparencyIndex;
            return -1;
        }

        /** 语义子档 -> 协议编号，未知返回 -1。 */
        int subIndex(int level) {
            if (level == ANC_SMART) return smartIndex;
            if (level == ANC_DEEP) return deepIndex;
            if (level == ANC_MEDIUM) return mediumIndex;
            if (level == ANC_LIGHT) return lightIndex;
            return -1;
        }

        /** 协议编号 -> 语义子档；非子档返回 -1。 */
        int levelForSubIndex(int idx) {
            if (idx == smartIndex) return ANC_SMART;
            if (idx == deepIndex) return ANC_DEEP;
            if (idx == mediumIndex) return ANC_MEDIUM;
            if (idx == lightIndex) return ANC_LIGHT;
            return -1;
        }

        /** 协议编号 -> 主模式（0/1/3），未知返回 -1。 */
        int listenModeForIndex(int idx) {
            if (idx < 0) return -1;
            if (isOff(idx)) return 0;
            if (isTransparency(idx)) return 3;
            if (idx == ancMainIndex || levelForSubIndex(idx) >= 0) return 1;
            return -1;
        }

        /** 协议编号 -> 语义子档；普通 ANC 主模式返回 -1。 */
        int levelForIndex(int idx) {
            return levelForSubIndex(idx);
        }
    }

    static final AncLayout ANC_LAYOUT_AIR4_PRO = new AncLayout(
            "oppo", ANC_OFF, ANC_OFF_ALT, ANC_ON, ANC_TRANSPARENCY, ANC_TRANSPARENCY_ALT,
            ANC_SMART, ANC_DEEP, ANC_MEDIUM, ANC_LIGHT);
    static final AncLayout ANC_LAYOUT_REALME = new AncLayout(
            "realme", 0, -1, 3, 1, -1, 5, 3, 4, 2);

    private HeyMelodyProtocol() {
    }

    static int replyCmd(int cmd) {
        return cmd | 0x8000;
    }

    static byte[] encode(int cmd, int seq, byte[] payload) {
        byte[] p = payload == null ? new byte[0] : payload;
        if (7 + p.length > MAX_BODY) throw new IllegalArgumentException("payload too large");
        byte[] body = new byte[7 + p.length];
        body[0] = 0x00; // ctrl: 单帧
        body[1] = 0x00; // reserved
        body[2] = (byte) (cmd & 0xFF);
        body[3] = (byte) ((cmd >> 8) & 0xFF);
        body[4] = (byte) (seq & 0xFF);
        body[5] = (byte) (p.length & 0xFF);
        body[6] = (byte) ((p.length >> 8) & 0xFF);
        System.arraycopy(p, 0, body, 7, p.length);

        byte[] out = new byte[1 + (body.length < 0x80 ? 1 : 2) + body.length];
        int pos = 0;
        out[pos++] = (byte) SYNC;
        if (body.length < 0x80) {
            out[pos++] = (byte) body.length;
        } else {
            out[pos++] = (byte) ((body.length & 0x7F) | 0x80);
            out[pos++] = (byte) ((body.length >> 7) & 0x7F);
        }
        System.arraycopy(body, 0, out, pos, body.length);
        return out;
    }

    static final class Frame {
        final int command;
        final int seq;
        final byte[] payload;

        Frame(int command, int seq, byte[] payload) {
            this.command = command;
            this.seq = seq;
            this.payload = payload;
        }
    }

    /** 流式拆帧，支持 1~2 字节变长长度和 ctrl 低 2 位分片重组。 */
    static final class FrameParser {
        private byte[] buf = new byte[512];
        private int len = 0;
        private byte[] partial = null;

        void reset() {
            len = 0;
            partial = null;
        }

        List<Frame> feed(byte[] data, int off, int n) {
            List<Frame> out = new ArrayList<>();
            if (n <= 0) return out;
            ensure(len + n);
            System.arraycopy(data, off, buf, len, n);
            len += n;

            while (true) {
                int start = -1;
                for (int i = 0; i < len; i++) {
                    if ((buf[i] & 0xFF) == SYNC) {
                        start = i;
                        break;
                    }
                }
                if (start < 0) {
                    len = 0;
                    break;
                }
                if (start > 0) {
                    System.arraycopy(buf, start, buf, 0, len - start);
                    len -= start;
                }
                if (len < 2) break;

                int b = buf[1] & 0xFF;
                boolean two = (b & 0x80) != 0;
                int headerLen = two ? 3 : 2;
                if (len < headerLen) break;
                int bodyLen = two ? ((b & 0x7F) | ((buf[2] & 0x7F) << 7)) : (b & 0x7F);
                if (bodyLen > MAX_BODY) {
                    System.arraycopy(buf, 1, buf, 0, len - 1);
                    len -= 1;
                    continue;
                }
                int total = headerLen + bodyLen;
                if (len < total) break;

                byte[] body = Arrays.copyOfRange(buf, headerLen, total);
                System.arraycopy(buf, total, buf, 0, len - total);
                len -= total;
                Frame f = assemble(body);
                if (f != null) out.add(f);
            }
            return out;
        }

        private Frame assemble(byte[] body) {
            if (body.length < 2) return null;
            int fsn = body[0] & 0x03;
            byte[] packet;
            if (fsn == 0) {
                partial = null;
                packet = Arrays.copyOfRange(body, 2, body.length);
            } else {
                if (body.length < 3) return null;
                byte[] part = Arrays.copyOfRange(body, 3, body.length);
                if (fsn == 1) {
                    partial = part;
                    return null;
                }
                if (partial == null) return null;
                byte[] merged = new byte[partial.length + part.length];
                System.arraycopy(partial, 0, merged, 0, partial.length);
                System.arraycopy(part, 0, merged, partial.length, part.length);
                if (fsn == 2) {
                    partial = merged;
                    return null;
                }
                partial = null;
                packet = merged;
            }
            if (packet.length < 5) return null;
            int cmd = (packet[0] & 0xFF) | ((packet[1] & 0xFF) << 8);
            int seq = packet[2] & 0xFF;
            // payLen 在 packet[3..4]，部分固件（如 Air4 Pro v125 的 0x8114）会写错；
            // 外层长度已经定界，这里按实际剩余字节取 payload，避免丢帧。
            byte[] payload = Arrays.copyOfRange(packet, 5, packet.length);
            return new Frame(cmd, seq, payload);
        }

        private void ensure(int cap) {
            if (cap <= buf.length) return;
            int n = buf.length;
            while (n < cap) n *= 2;
            buf = Arrays.copyOf(buf, n);
        }
    }

    // ==================== 负载构造 ====================

    static byte[] empty() {
        return new byte[0];
    }

    static byte[] queryAnc() {
        return new byte[]{0x01, 0x01};
    }

    static byte[] vendorId() {
        return new byte[]{(byte) 0x9A, 0x07};
    }

    static byte[] setAnc(int protocolIndex) {
        if (protocolIndex < 0) protocolIndex = 0;
        int bytes = protocolIndex / 8 + 1;
        byte[] out = new byte[2 + bytes];
        out[0] = 0x01;
        out[1] = 0x01;
        out[2 + protocolIndex / 8] = (byte) (1 << (protocolIndex % 8));
        return out;
    }

    static byte[] queryFeatures(int[] ids) {
        byte[] out = new byte[1 + ids.length];
        out[0] = (byte) ids.length;
        for (int i = 0; i < ids.length; i++) out[1 + i] = (byte) ids[i];
        return out;
    }

    static byte[] queryFeatures() {
        return queryFeatures(QUERY_FEATURES);
    }

    static byte[] setFeature(int id, boolean on) {
        return new byte[]{(byte) id, (byte) (on ? 1 : 0)};
    }

    static byte[] setEq(int presetId) {
        return new byte[]{(byte) presetId};
    }

    static byte[] setSpatialMode(int mode) {
        return new byte[]{(byte) mode};
    }

    /** 0x0400：1 开始查找（耳机响铃约 50 秒），0 停止。 */
    static byte[] findEarbuds(boolean on) {
        return new byte[]{(byte) (on ? 1 : 0)};
    }

    /** 0x0401：一次写入一条触摸操控记录 [count=1][deviceType][button][action][fn]。 */
    static byte[] setGesture(int deviceType, int button, int action, int fn) {
        return new byte[]{1, (byte) deviceType, (byte) button, (byte) action, (byte) fn};
    }

    static byte[] registerNotify(int[] ids) {
        List<Integer> kept = new ArrayList<>();
        if (ids != null) {
            for (int id : ids) {
                if (id >= 0 && id < 0xF0) kept.add(id);
            }
        }
        byte[] out = new byte[1 + kept.size()];
        out[0] = (byte) kept.size();
        for (int i = 0; i < kept.size(); i++) out[1 + i] = (byte) (int) kept.get(i);
        return out;
    }

    // ==================== 解析 ====================

    static int status(byte[] payload) {
        if (payload == null || payload.length == 0) return -1;
        return payload[0] & 0xFF;
    }

    private static byte[] statusBody(byte[] payload) {
        if (payload == null || payload.length < 1 || payload[0] != 0) return null;
        return Arrays.copyOfRange(payload, 1, payload.length);
    }

    static final class Battery {
        int left = -1, right = -1, batteryCase = -1;
        boolean leftCharging, rightCharging, caseCharging;
    }

    static Battery decodeBattery(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null) return null;
        return decodeBatteryList(body);
    }

    /** 0x0204 事件 1 推送：payload 形如 [01][count][type,packed]… */
    static Battery decodeBatteryPush(byte[] payload) {
        if (payload == null || payload.length < 2 || payload[0] != 0x01) return null;
        return decodeBatteryList(Arrays.copyOfRange(payload, 1, payload.length));
    }

    private static Battery decodeBatteryList(byte[] body) {
        Battery b = new Battery();
        if (body.length < 1) return b;
        int count = Math.min(body[0] & 0xFF, (body.length - 1) / 2);
        for (int i = 0; i < count; i++) {
            int type = body[1 + i * 2] & 0xFF;
            int packed = body[2 + i * 2] & 0xFF;
            int level = packed & 0x7F;
            boolean charging = (packed & 0x80) != 0;
            if (type == 1) {
                b.left = level;
                b.leftCharging = charging;
            } else if (type == 2) {
                b.right = level;
                b.rightCharging = charging;
            } else if (type == 3) {
                b.batteryCase = level;
                b.caseCharging = charging;
            }
        }
        return b;
    }

    /** 解析 0x810C 或 0x0204 事件 3 的 ANC 状态，返回当前生效的协议编号；未知返回 -1。 */
    static int decodeAncIndex(byte[] payload) {
        return decodeAncIndex(payload, ANC_LAYOUT_AIR4_PRO);
    }

    static int decodeAncIndex(byte[] payload, AncLayout layout) {
        if (payload == null || payload.length < 2 || payload[0] != 0) return -1;
        return decodeAncBody(Arrays.copyOfRange(payload, 1, payload.length), layout);
    }

    static int decodeAncPush(byte[] payload) {
        return decodeAncPush(payload, ANC_LAYOUT_AIR4_PRO);
    }

    static int decodeAncPush(byte[] payload, AncLayout layout) {
        if (payload == null || payload.length < 2 || payload[0] != 0x03) return -1;
        byte[] body = Arrays.copyOfRange(payload, 1, payload.length);
        if (body.length == 0) return -1;
        // realme 的 ANC 推送是 2 字节 [type, value]，其中 type=1 表示位图。
        if (body.length == 2) {
            if (body[0] == 1) return firstSetBit(body, 1, body.length);
            if (body[0] == 2) return levelToIndex(body[1] & 0xFF, layout);
            return -1;
        }
        return decodeAncBody(body, layout);
    }

    /** 智能动态模式下的实时档位推送（事件 3 内层类型 4），不代表用户切换到了固定档位。 */
    static boolean isSmartLevelPush(byte[] payload) {
        return payload != null && payload.length >= 3 && payload[0] == 0x03
                && (payload[1] & 0xFF) == 4;
    }

    private static int decodeAncBody(byte[] body, AncLayout layout) {
        if (body == null || body.length < 1) return -1;
        int inner = body[0] & 0xFF;
        if (inner == 1) return decodeCurrentModeDto(body, 1, layout);
        if (inner == 4) {
            // 智能降噪实时档位：mType=1 位图。只作为当前模式编号参考。
            if (body.length >= 2 && (body[1] & 0xFF) == 1) return firstSetBit(body, 2, body.length);
            return -1;
        }
        return -1;
    }

    private static int decodeCurrentModeDto(byte[] body, int off, AncLayout layout) {
        if (body.length <= off) return -1;
        int mType = body[off] & 0xFF;
        if (mType == 1) return firstSetBit(body, off + 1, body.length);
        if (mType == 2 && body.length > off + 1) return levelToIndex(body[off + 1] & 0xFF, layout);
        return -1;
    }

    private static int levelToIndex(int level, AncLayout layout) {
        // 该 DTO 的 value 在不同固件里含义不完全一致；Air4 Pro 使用位图 mType=1，
        // 这里仅在值恰好落在该机型已知编号时采用，避免误判主模式。
        AncLayout use = layout == null ? ANC_LAYOUT_AIR4_PRO : layout;
        if (use == ANC_LAYOUT_AIR4_PRO) {
            if (level == ANC_DEEP || level == ANC_MEDIUM || level == ANC_LIGHT || level == ANC_SMART) {
                return level;
            }
            if (level == ANC_OFF || level == ANC_TRANSPARENCY) return level;
            return -1;
        }
        return use.listenModeForIndex(level) >= 0 ? level : -1;
    }

    private static int firstSetBit(byte[] bytes, int from, int to) {
        for (int i = Math.max(0, from); i < Math.min(bytes.length, to); i++) {
            int v = bytes[i] & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                if ((v & (1 << bit)) != 0) return (i - from) * 8 + bit;
            }
        }
        return -1;
    }

    /** 0x810D：返回设备实际报告的功能开关原始值；未报告的编号不在 map 中。 */
    static Map<Integer, Integer> decodeFeatures(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null) return null;
        Map<Integer, Integer> out = new LinkedHashMap<>();
        if (body.length < 1) return out;
        int count = body[0] & 0xFF;
        for (int i = 0; i < count && 3 + i * 2 <= body.length; i++) {
            int id = body[1 + i * 2] & 0xFF;
            int value = body[2 + i * 2] & 0xFF;
            out.put(id, value);
        }
        return out;
    }

    static Integer decodeEqCurrent(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null || body.length < 1) return null;
        return body[0] & 0xFF;
    }

    static final class EqPreset {
        int id;
        String name;
        boolean selected;
        int minValue;
        int maxValue;
        int[] frequencies;
        int[] gains;
    }

    static List<EqPreset> decodeEqPresets(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null) return null;
        return decodeEqList(body);
    }

    static List<EqPreset> decodeEqList(byte[] list) {
        if (list == null || list.length < 1) return null;
        int count = list[0] & 0xFF;
        List<EqPreset> out = new ArrayList<>();
        int off = 1;
        for (int i = 0; i < count; i++) {
            if (off + 5 > list.length) break;
            boolean selected = list[off] != 0;
            int min = (byte) list[off + 1];
            int max = (byte) list[off + 2];
            int id = list[off + 3] & 0xFF;
            int nameLen = list[off + 4] & 0xFF;
            int nameStart = off + 5;
            if (nameStart + nameLen > list.length) break;
            String name = new String(list, nameStart, nameLen, StandardCharsets.UTF_8);
            int bandOff = nameStart + nameLen;
            if (bandOff >= list.length) break;
            int bandCount = list[bandOff] & 0xFF;
            bandOff++;
            int[] freqs = new int[bandCount];
            int[] gains = new int[bandCount];
            boolean ok = true;
            for (int b = 0; b < bandCount; b++) {
                if (bandOff + 3 > list.length) {
                    ok = false;
                    break;
                }
                freqs[b] = (list[bandOff] & 0xFF) | ((list[bandOff + 1] & 0xFF) << 8);
                gains[b] = (byte) list[bandOff + 2];
                bandOff += 3;
            }
            if (!ok) break;
            boolean dup = false;
            for (EqPreset p : out) {
                if (p.id == id) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                EqPreset p = new EqPreset();
                p.id = id;
                p.name = name;
                p.selected = selected;
                p.minValue = min;
                p.maxValue = max;
                p.frequencies = freqs;
                p.gains = gains;
                out.add(p);
            }
            off = bandOff;
        }
        return out;
    }

    static int decodeEqCurrentPush(byte[] payload) {
        if (payload == null || payload.length == 0) return -1;
        if (payload.length >= 2 && payload[0] == 0) return payload[1] & 0xFF;
        return payload[0] & 0xFF;
    }

    static final class GestureRecord {
        int deviceType;
        int button;
        int action;
        int fn;

        GestureRecord(int deviceType, int button, int action, int fn) {
            this.deviceType = deviceType;
            this.button = button;
            this.action = action;
            this.fn = fn;
        }
    }

    /** 0x8108：[status][count] 后每条 4 字节 [deviceType][button][action][fn]。 */
    static List<GestureRecord> decodeGestures(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null || body.length < 1) return null;
        int count = body[0] & 0xFF;
        if (body.length < 1 + count * 4) return null;
        List<GestureRecord> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int at = 1 + i * 4;
            out.add(new GestureRecord(body[at] & 0xFF, body[at + 1] & 0xFF,
                    body[at + 2] & 0xFF, body[at + 3] & 0xFF));
        }
        return out;
    }

    static final class Peer {
        String name;
        boolean connected;
        boolean thisDevice;
        boolean audioActive;
    }

    static List<Peer> decodePeers(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null) return null;
        return decodePeerList(body);
    }

    /** 0x0204 事件 6 推送：payload 形如 [06][count][entries]… */
    static List<Peer> decodePeerPush(byte[] payload) {
        if (payload == null || payload.length < 2 || payload[0] != 0x06) return null;
        return decodePeerList(Arrays.copyOfRange(payload, 1, payload.length));
    }

    static List<Peer> decodePeerList(byte[] list) {
        if (list == null || list.length < 1) return new ArrayList<>();
        int count = list[0] & 0xFF;
        List<Peer> out = new ArrayList<>();
        int at = 1;
        for (int i = 0; i < count && at + 10 <= list.length; i++) {
            int entryLen = list[at + 6] & 0xFF;
            int state = list[at + 7] & 0xFF;
            int flags = list[at + 8] & 0xFF;
            int nameLen = list[at + 9] & 0xFF;
            int nameStart = at + 10;
            int nameEnd = nameStart + nameLen;
            if (nameEnd > list.length) break;
            boolean macNonZero = false;
            for (int b = 0; b < 6; b++) {
                if (list[at + b] != 0) {
                    macNonZero = true;
                    break;
                }
            }
            if (macNonZero) {
                Peer p = new Peer();
                p.name = new String(list, nameStart, nameLen, StandardCharsets.UTF_8);
                p.connected = state == 0x02;
                p.thisDevice = (flags & 0x01) != 0;
                p.audioActive = (flags & 0x04) != 0;
                out.add(p);
            }
            int next = nameEnd + (entryLen - nameLen - 3);
            at = (next >= nameEnd && next <= list.length) ? next : nameEnd;
        }
        return out;
    }

    static String decodeProductId(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null || body.length < 3) return null;
        int v = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8) | ((body[2] & 0xFF) << 16);
        return String.format(Locale.US, "%06X", v);
    }

    static final class VersionInfo {
        String summary = "";
        String earVersion = "";
    }

    /** 0x8105：[status][count][ASCII "device,type,version,..."]。 */
    static VersionInfo decodeVersion(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null || body.length < 2) return null;
        int count = body[0] & 0xFF;
        String csv = new String(body, 1, body.length - 1, StandardCharsets.UTF_8);
        String[] fields = csv.split(",", -1);
        if (fields.length != count * 3) return null;
        VersionInfo info = new VersionInfo();
        StringBuilder ears = new StringBuilder();
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < count; i++) {
            int device = parseIntSafe(fields[i * 3], -1);
            int type = parseIntSafe(fields[i * 3 + 1], -1);
            String ver = fields[i * 3 + 2].trim();
            if (ver.isEmpty()) continue;
            if (all.length() > 0) all.append(" / ");
            all.append(ver);
            if (type == 2 && (device == 1 || device == 2) && !"000".equals(ver)) {
                if (ears.indexOf(ver) < 0) {
                    if (ears.length() > 0) ears.append("/");
                    ears.append(ver);
                }
            }
        }
        info.summary = all.toString();
        info.earVersion = ears.length() > 0 ? ears.toString() : info.summary;
        return info;
    }

    static int decodeSpatialMode(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null || body.length < 1) return -1;
        int mode = body[0] & 0xFF;
        return mode <= 2 ? mode : -1;
    }

    static int[] decodeNotifySupport(byte[] payload) {
        byte[] body = statusBody(payload);
        if (body == null || body.length < 1) return null;
        int count = body[0] & 0xFF;
        int n = Math.min(count, body.length - 1);
        int[] ids = new int[n];
        for (int i = 0; i < n; i++) ids[i] = body[1 + i] & 0xFF;
        return ids;
    }

    private static int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    static String modelName(String productId) {
        if (productId == null) return "";
        switch (productId.toUpperCase(Locale.ROOT)) {
            case "067C10":
                return "OPPO Enco Air4 Pro";
            case "067410":
                return "OPPO Enco X3";
            case "06EC10":
                return "OPPO Enco X4";
            case "068C10":
                return "OPPO Enco Free4";
            case "065C10":
                return "OPPO Enco Air3 Pro";
            case PID_REALME_BUDS_AIR5_PRO:
                return "realme Buds Air 5 Pro";
            default:
                return "OPPO / realme 耳机 (" + productId.toUpperCase(Locale.ROOT) + ")";
        }
    }

    static boolean isRealmeProduct(String productId) {
        return productId != null && PID_REALME_BUDS_AIR5_PRO.equalsIgnoreCase(productId.trim());
    }

    /**
     * 判断当前连接是否按 realme 协议布局处理：PID 优先，已知 OPPO PID 不误判；
     * PID 尚未读回时仅对真实蓝牙名兜底（App 占位显示名与用户改名的设备不参与识别）。
     */
    static boolean isRealme(String productId, String deviceName) {
        String pid = productId == null ? "" : productId.trim();
        if (!pid.isEmpty()) {
            if (isRealmeProduct(pid)) return true;
            if (isKnownOppoProduct(pid)) return false;
        }
        if (deviceName != null && !isPlaceholderDeviceName(deviceName)) {
            String u = deviceName.toUpperCase(Locale.ROOT);
            if (u.contains("REALME")) return true;
        }
        return false;
    }

    /** 连接时拿不到蓝牙名称使用的占位名，不参与 realme / 型号识别。 */
    static final String FALLBACK_DEVICE_NAME = "蓝牙耳机";
    /** 无法确定型号时的展示名；同时也是需排除的占位串。 */
    static final String GENERIC_MODEL_NAME = "OPPO / 一加 / realme 耳机";

    private static boolean isPlaceholderDeviceName(String deviceName) {
        if (deviceName == null) return false;
        String name = deviceName.trim();
        return name.equalsIgnoreCase(FALLBACK_DEVICE_NAME) || name.equalsIgnoreCase("耳机")
                || name.equalsIgnoreCase("OPPO 耳机") || name.equalsIgnoreCase("OPPO / realme 耳机")
                || name.equalsIgnoreCase(GENERIC_MODEL_NAME);
    }

    private static boolean isKnownOppoProduct(String productId) {
        switch (productId.toUpperCase(Locale.ROOT)) {
            case "067C10":
            case "067410":
            case "06EC10":
            case "068C10":
            case "065C10":
                return true;
            default:
                return false;
        }
    }

    static AncLayout ancLayoutFor(String productId, String deviceName) {
        return isRealme(productId, deviceName) ? ANC_LAYOUT_REALME : ANC_LAYOUT_AIR4_PRO;
    }

    static String guessModel(String deviceName) {
        if (deviceName != null && !isPlaceholderDeviceName(deviceName)) {
            String u = deviceName.toUpperCase(Locale.ROOT);
            if (u.contains("REALME")) {
                if (u.contains("AIR 5 PRO")) return "realme Buds Air 5 Pro";
                return "realme 耳机";
            }
            if (u.contains("AIR4 PRO")) return "OPPO Enco Air4 Pro";
            if (u.contains("ENCO")) return "OPPO Enco 系列";
        }
        return GENERIC_MODEL_NAME;
    }

    static boolean looksLikeOppo(String deviceName) {
        if (deviceName == null) return false;
        String u = deviceName.toUpperCase(Locale.ROOT);
        return u.contains("ENCO") || u.contains("OPPO") || u.contains("ONEPLUS")
                || u.contains("ONE PLUS") || u.contains("REALME");
    }

    static String cmdName(int cmd) {
        switch (cmd) {
            case CMD_CAPABILITY: return "查询能力";
            case CMD_VENDOR_ID: return "发送厂商ID";
            case CMD_PRODUCT_ID: return "查询产品ID";
            case CMD_VERSION: return "查询固件";
            case CMD_BATTERY: return "查询电量";
            case CMD_GESTURES: return "查询耳机操控";
            case CMD_ANC: return "查询降噪";
            case CMD_FEATURES: return "查询功能开关";
            case CMD_EQ_CURRENT: return "查询当前音效";
            case CMD_PEERS: return "查询已连接设备";
            case CMD_EQ_ALL: return "查询音效列表";
            case CMD_SPATIAL: return "查询空间音效";
            case CMD_NOTIFY_SUPPORT: return "查询通知能力";
            case CMD_REGISTER_NOTIFY: return "注册通知";
            case CMD_FIND: return "查找耳机";
            case CMD_SET_GESTURE: return "设置耳机操控";
            case CMD_SET_FEATURE: return "设置功能开关";
            case CMD_SET_ANC: return "设置降噪";
            case CMD_SET_EQ: return "切换音效";
            case CMD_SET_SPATIAL: return "设置空间音效";
            case CMD_PUSH: return "推送";
            case CMD_PUSH_FEATURE: return "功能开关推送";
            case CMD_PUSH_EQ_CURRENT: return "当前音效推送";
            case CMD_PUSH_EQ_LIST: return "音效列表推送";
            case CMD_PUSH_SPATIAL: return "空间音效推送";
            default: return String.format(Locale.US, "0x%04X", cmd);
        }
    }

    static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format(Locale.US, "%02X ", b & 0xFF));
        return sb.toString().trim();
    }

    static String hexHead(byte[] data, int maxBytes) {
        if (data == null) return "";
        int n = Math.min(data.length, maxBytes);
        byte[] cut = Arrays.copyOf(data, n);
        String s = hex(cut);
        return data.length > n ? s + " …" : s;
    }
}
