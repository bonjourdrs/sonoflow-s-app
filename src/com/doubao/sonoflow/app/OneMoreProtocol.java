package com.doubao.sonoflow.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 1MORE SonoFlow S（HC905S）串口（SPP）协议常量与编码。
 *
 * 协议依据：1MORE 官方 App 2.4.6（com.onemore.connect）反编译代码
 * （CmdKt / DispatcherKt / CustomSoundActivity / ConstKt）与 PairFree 的 docs/1more/PROTOCOL.md。
 *
 * 帧格式（手机 → 耳机）：11 01 | cmd(2, 大端) | len(2, 大端, 仅负载长度) | seq(2, 大端) | xor(前 8 字节异或) | payload
 * 耳机 → 手机：以 01 开头（第二字节 00/01 都见过），其余同构。
 */
final class OneMoreProtocol {
    private OneMoreProtocol() {}

    // ---- 命令码 ----
    static final int CMD_HANDSHAKE = 0x004D;
    static final int CMD_GET_BINAURAL_INFO = 0x004E;
    static final int CMD_SET_EQ_PARAMETERS = 0x0053;
    static final int CMD_GET_EQ_PARAMETERS = 0x0054;
    static final int CMD_SET_LISTEN_MODE = 0x005E;
    static final int CMD_GET_LISTEN_MODE = 0x005F;
    static final int CMD_SET_PRESET_SOUND = 0x0069;
    static final int CMD_GET_PRESET_SOUND = 0x006A;
    static final int CMD_SET_CONNECTION_MODE = 0x006B;
    static final int CMD_GET_CONNECTION_MODE = 0x006C;
    static final int CMD_SET_DUAL_DEVICE = 0x0076;
    static final int CMD_GET_DUAL_DEVICE = 0x0077;
    static final int CMD_SET_SPATIAL_AUDIO = 0x0082;
    static final int CMD_GET_SPATIAL_AUDIO = 0x0083;

    // ---- 聆听（降噪）模式 ----
    static final int LISTEN_OFF = 0;
    static final int LISTEN_ANC = 1;
    static final int LISTEN_TRANSPARENT = 3;

    // ---- 连接模式（006B/006C）----
    static final int CONN_STANDARD = 0;
    static final int CONN_GAME = 1;
    static final int CONN_LDAC = 2;

    // ---- 预设音效（0069/006A），与官方 App 顺序一致 ----
    static final int PRESET_CUSTOM = 12;
    static final String[] PRESET_NAMES = {
            "专业录音室", "低频舒缓", "低音增强", "人声", "古典", "播客",
            "沉浸", "电音", "嘻哈", "沙发音乐", "流行", "人声增强", "自定义音效"
    };

    // ---- SonoFlow S 自定义 EQ 频段（官方 App 2.4.6 CustomSoundActivity#getEqBandConfig）----
    static final int EQ_BANDS = 10;
    static final int[] EQ_HZ = {68, 288, 682, 1600, 2000, 3560, 4800, 7192, 9300, 13236};
    static final int[] EQ_Q = {60, 70, 80, 90, 100, 140, 150, 200, 220, 200};
    static final String[] EQ_LABELS = {"68", "288", "682", "1.6k", "2k", "3.5k", "4.8k", "7.4k", "9.3k", "13.2k"};

    /**
     * 官方 App 的增益模型：界面值 0..120，60 为 0 dB，raw = 1200 + ui * 5。
     * 0 dB → raw 1500（SonoFlow S 的 gainBValue=1200），±3 dB 对应 raw 1200..1800，步进 0.05 dB。
     */
    static final int EQ_UI_MIN = 0;
    static final int EQ_UI_MAX = 120;
    static final int EQ_UI_ZERO = 60;
    static final int EQ_RAW_AT_UI_ZERO = 1500;
    static final int EQ_RECORD_SIZE = 7;

    static final byte[] EMPTY = new byte[0];

    // ---------- 编解码辅助 ----------

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    static int rawFromUi(int ui) {
        return 1200 + clamp(ui, EQ_UI_MIN, EQ_UI_MAX) * 5;
    }

    static int uiFromRaw(int raw) {
        return clamp(Math.round((raw - 1200) / 5f), EQ_UI_MIN, EQ_UI_MAX);
    }

    /** 组一帧：11 01 | cmd | len | seq | xor | payload。 */
    static byte[] encode(int cmd, int seq, byte[] payload) {
        byte[] p = payload == null ? EMPTY : payload;
        byte[] f = new byte[9 + p.length];
        f[0] = 0x11;
        f[1] = 0x01;
        f[2] = (byte) ((cmd >> 8) & 0xFF);
        f[3] = (byte) (cmd & 0xFF);
        f[4] = (byte) ((p.length >> 8) & 0xFF);
        f[5] = (byte) (p.length & 0xFF);
        f[6] = (byte) ((seq >> 8) & 0xFF);
        f[7] = (byte) (seq & 0xFF);
        int x = 0;
        for (int i = 0; i < 8; i++) x ^= f[i] & 0xFF;
        f[8] = (byte) x;
        System.arraycopy(p, 0, f, 9, p.length);
        return f;
    }

    /** 0054 读自定义 EQ 的负载：10 个频点，每个 2 字节大端。 */
    static byte[] buildEqReadPayload() {
        byte[] p = new byte[EQ_BANDS * 2];
        for (int i = 0; i < EQ_BANDS; i++) {
            p[i * 2] = (byte) ((EQ_HZ[i] >> 8) & 0xFF);
            p[i * 2 + 1] = (byte) (EQ_HZ[i] & 0xFF);
        }
        return p;
    }

    /** 0053 写自定义 EQ：每段 7 字节 = 01 | gain(2) | hz(2) | q(2)，均大端。 */
    static byte[] buildEqWritePayload(int[] uiGains) {
        byte[] p = new byte[EQ_BANDS * EQ_RECORD_SIZE];
        for (int i = 0; i < EQ_BANDS; i++) {
            int at = i * EQ_RECORD_SIZE;
            int raw = rawFromUi(uiGains != null && i < uiGains.length ? uiGains[i] : EQ_UI_ZERO);
            p[at] = 0x01;
            p[at + 1] = (byte) ((raw >> 8) & 0xFF);
            p[at + 2] = (byte) (raw & 0xFF);
            p[at + 3] = (byte) ((EQ_HZ[i] >> 8) & 0xFF);
            p[at + 4] = (byte) (EQ_HZ[i] & 0xFF);
            p[at + 5] = (byte) ((EQ_Q[i] >> 8) & 0xFF);
            p[at + 6] = (byte) (EQ_Q[i] & 0xFF);
        }
        return p;
    }

    /**
     * 解析 0054 应答：每段 7 字节 = 01 | gain(2) | hz(2) | q(2)。
     * 返回界面值 0..120 数组；仅负载长度不足（<70）时返回 null。
     * 逐段容错：单段 raw 落在合法窗口（1000..2000）之外时，该段按 0 dB（60）返回，不影响其余频段。
     */
    static int[] parseEqRead(byte[] p) {
        if (p == null || p.length < EQ_BANDS * EQ_RECORD_SIZE) return null;
        int[] out = new int[EQ_BANDS];
        int valid = 0;
        for (int i = 0; i < EQ_BANDS; i++) {
            int at = i * EQ_RECORD_SIZE;
            int raw = ((p[at + 1] & 0xFF) << 8) | (p[at + 2] & 0xFF);
            if (raw < 1000 || raw > 2000) {
                out[i] = EQ_UI_ZERO;
            } else {
                valid++;
                out[i] = uiFromRaw(raw);
            }
        }
        if (valid == 0) return null; // 整帧 10 段全部越界，视为无效应答
        return out;
    }

    static boolean isKnownReplyCommand(int cmd) {
        switch (cmd) {
            case CMD_HANDSHAKE:
            case CMD_GET_BINAURAL_INFO:
            case CMD_SET_EQ_PARAMETERS:
            case CMD_GET_EQ_PARAMETERS:
            case CMD_SET_LISTEN_MODE:
            case CMD_GET_LISTEN_MODE:
            case CMD_SET_PRESET_SOUND:
            case CMD_GET_PRESET_SOUND:
            case CMD_SET_CONNECTION_MODE:
            case CMD_GET_CONNECTION_MODE:
            case CMD_SET_DUAL_DEVICE:
            case CMD_GET_DUAL_DEVICE:
            case CMD_SET_SPATIAL_AUDIO:
            case CMD_GET_SPATIAL_AUDIO:
                return true;
            default:
                return false;
        }
    }

    static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    static String hexHead(byte[] data, int maxBytes) {
        if (data == null) return "";
        int n = Math.min(data.length, maxBytes);
        StringBuilder sb = new StringBuilder(n * 2 + (data.length > n ? 3 : 0));
        for (int i = 0; i < n; i++) sb.append(String.format("%02x", data[i] & 0xFF));
        if (data.length > n) sb.append("...(").append(data.length).append("B)");
        return sb.toString();
    }

    static String cmdName(int cmd) {
        switch (cmd) {
            case CMD_HANDSHAKE: return "HANDSHAKE";
            case CMD_GET_BINAURAL_INFO: return "BATTERY";
            case CMD_SET_EQ_PARAMETERS: return "SET_EQ";
            case CMD_GET_EQ_PARAMETERS: return "GET_EQ";
            case CMD_SET_LISTEN_MODE: return "SET_LISTEN";
            case CMD_GET_LISTEN_MODE: return "GET_LISTEN";
            case CMD_SET_PRESET_SOUND: return "SET_PRESET";
            case CMD_GET_PRESET_SOUND: return "GET_PRESET";
            case CMD_SET_CONNECTION_MODE: return "SET_CONN";
            case CMD_GET_CONNECTION_MODE: return "GET_CONN";
            case CMD_SET_DUAL_DEVICE: return "SET_DUAL";
            case CMD_GET_DUAL_DEVICE: return "GET_DUAL";
            case CMD_SET_SPATIAL_AUDIO: return "SET_SPATIAL";
            case CMD_GET_SPATIAL_AUDIO: return "GET_SPATIAL";
            default: return String.format("0x%04X", cmd);
        }
    }

    // ---------- 收帧解析 ----------

    /**
     * 耳机应答帧的固定总长度（含 9 字节帧头）。1MORE 官方 App 按每命令固定长度切帧、不信任应答里的长度字段
     * （官方 BluetoothOrderConstents.getFeedbackLength）。实测 SonoFlow S 的 004E 应答长度字段写 000C，
     * 实际只发 10 字节负载（整帧 19 字节）；若按长度字段等 21 字节，会把下一帧开头吃进来导致整条流错位。
     * 返回 -1 表示未知命令，回退为按长度字段解析。
     */
    static int fixedReplyLength(int cmd) {
        switch (cmd) {
            case 0x0038: return 18;
            case 0x0039: return 21;
            case 0x003A: case 0x003B: case 0x003C: return 10;
            case 0x0049: return 10;
            case CMD_HANDSHAKE: return 10;
            case CMD_GET_BINAURAL_INFO: return 19;
            case 0x004F: return 26;
            case 0x005A: return 11;
            case CMD_SET_EQ_PARAMETERS: return 10;
            case CMD_GET_EQ_PARAMETERS: return 79;
            case 0x005E: case 0x005F: return 10;
            case 0x0062: case 0x0063: return 10;
            case 0x0064: case 0x0065: case 0x0066: case 0x0067: return 10;
            case CMD_SET_PRESET_SOUND: case CMD_GET_PRESET_SOUND: return 10;
            case CMD_SET_CONNECTION_MODE: case CMD_GET_CONNECTION_MODE: return 10;
            case 0x006F: case 0x0070: return 10;
            case 0x0071: case 0x0072: return 15;
            case 0x0073: return 12;
            case CMD_SET_DUAL_DEVICE: case CMD_GET_DUAL_DEVICE: return 10;
            case CMD_SET_SPATIAL_AUDIO: case CMD_GET_SPATIAL_AUDIO: return 10;
            case 0x0087: return 15;
            default: return -1;
        }
    }

    static final class Frame {
        final int command;
        final byte[] payload;

        Frame(int command, byte[] payload) {
            this.command = command;
            this.payload = payload;
        }
    }

    /**
     * 流式拆帧：
     * - 耳机帧以 0x01 开头（第二字节 0x00/0x01 均可；官方 App 甚至不校验 XOR）。
     * - XOR 正确即接受；XOR 不对但命令码已知且头两字节为 01 00/01 01 时也接受（与 PairFree 一致）。
     * - 以 0xFE 开头的 13 字节帧（官方 App 预期但未知含义）直接跳过。
     */
    static final class FrameParser {
        private static final int MAX_PAYLOAD = 512;
        private byte[] buf = new byte[512];
        private int len = 0;

        void reset() {
            len = 0;
        }

        List<Frame> feed(byte[] data, int off, int n) {
            List<Frame> out = new ArrayList<>();
            if (n <= 0) return out;
            if (len + n > buf.length) {
                int need = len + n;
                int cap = buf.length;
                while (cap < need) cap *= 2;
                buf = Arrays.copyOf(buf, cap);
            }
            System.arraycopy(data, off, buf, len, n);
            len += n;

            int pos = 0;
            while (pos < len) {
                int avail = len - pos;
                int b0 = buf[pos] & 0xFF;
                if (b0 == 0xFE) {
                    if (avail < 13) break;
                    pos += 13;
                    continue;
                }
                if (b0 != 0x01) {
                    pos++;
                    continue;
                }
                if (avail < 9) break;
                int second = buf[pos + 1] & 0xFF;
                int cmd = ((buf[pos + 2] & 0xFF) << 8) | (buf[pos + 3] & 0xFF);
                int fixed = fixedReplyLength(cmd);
                int total;
                if (fixed > 0) {
                    total = fixed; // 已知命令按官方固定长度切帧，忽略应答里可能错误的长度字段
                } else {
                    int plen = ((buf[pos + 4] & 0xFF) << 8) | (buf[pos + 5] & 0xFF);
                    if (plen > MAX_PAYLOAD) {
                        pos++;
                        continue;
                    }
                    total = 9 + plen;
                }
                if (avail < total) break;
                int x = 0;
                for (int i = 0; i < 8; i++) x ^= buf[pos + i] & 0xFF;
                boolean xorOk = x == (buf[pos + 8] & 0xFF);
                boolean headerOk = second == 0x00 || second == 0x01;
                if (xorOk || (headerOk && isKnownReplyCommand(cmd))) {
                    byte[] payload = Arrays.copyOfRange(buf, pos + 9, pos + total);
                    out.add(new Frame(cmd, payload));
                    pos += total;
                } else {
                    pos++;
                }
            }
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, len - pos);
                len -= pos;
            }
            return out;
        }
    }
}