package com.doubao.sonoflow.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * 设备能力配置中心：集中管理通用功能与机型专属功能。
 *
 * 后端按当前耳机生成 Features，并随状态 JSON 输出 features 字段；
 * 前端只读取 features 决定显示/隐藏哪些控制项，不再按协议平台分支。
 * 机型私有的触摸功能掩码和名称同样集中在这里。
 */
final class DeviceProfile {
    private DeviceProfile() {
    }

    static final class Features {
        boolean batteryComponents;   // false: 单一整机电量；true: 左/右/盒三路电量
        boolean ancLevels;           // 降噪子档（智能动态/深度/中度/轻度）
        boolean spatialSupported;
        boolean spatialModes;        // false: 仅开/关；true: 0 关 / 1 固定 / 2 头部跟踪
        boolean highQualitySupported;
        String highQualityType;      // ldac / hires
        String highQualityLabel;     // LDAC / Hi-Res 模式
        boolean highQualityConflictsWithSpatial;
        boolean gameMode;
        boolean eqPresets;
        String eqStyle;              // grid: 本地固定预设网格；master: 耳机上报预设列表
        String eqLabel;              // 风格音效 / Enco Master 调音
        boolean customEq;
        boolean dualSupported;
        boolean dualPeers;           // 是否展示耳机上报的已连接设备列表
        boolean gestures;
        boolean findEarbuds;
        boolean personalNoise;
        boolean wearDetection;
        boolean guide;
        String heroImage;
    }

    static Features onemore() {
        Features f = new Features();
        f.batteryComponents = false;
        f.ancLevels = false;
        f.spatialSupported = true;
        f.spatialModes = false;
        f.highQualitySupported = true;
        f.highQualityType = "ldac";
        f.highQualityLabel = "LDAC";
        f.highQualityConflictsWithSpatial = true;
        f.gameMode = true;
        f.eqPresets = true;
        f.eqStyle = "grid";
        f.eqLabel = "风格音效";
        f.customEq = true;
        f.dualSupported = true;
        f.dualPeers = false;
        f.gestures = false;
        f.findEarbuds = false;
        f.personalNoise = false;
        f.wearDetection = false;
        f.guide = true;
        f.heroImage = "img/headphones.png";
        return f;
    }

    static Features heymelody(boolean spatialSupported, boolean spatialModes, boolean hiResSupported,
                              boolean gameSupported, boolean dualSupported, boolean gesturesSupported,
                              boolean personalNoiseSupported, boolean wearDetectionSupported) {
        Features f = new Features();
        f.batteryComponents = true;
        f.ancLevels = true;
        f.spatialSupported = spatialSupported;
        f.spatialModes = spatialSupported && spatialModes;
        f.highQualitySupported = hiResSupported;
        f.highQualityType = "hires";
        f.highQualityLabel = "Hi-Res 模式";
        // OPPO 官方配置虽有 spatialHiResMutex 字段，但实测相关型号可同时读回开启，不强制互斥
        f.highQualityConflictsWithSpatial = false;
        f.gameMode = gameSupported;
        f.eqPresets = true;
        f.eqStyle = "master";
        f.eqLabel = "Enco Master 调音";
        f.customEq = false;
        f.dualSupported = dualSupported;
        f.dualPeers = true;
        f.gestures = gesturesSupported;
        f.findEarbuds = true;
        f.personalNoise = personalNoiseSupported;
        f.wearDetection = wearDetectionSupported;
        f.guide = false;
        f.heroImage = "img/enco_air4_pro.png";
        return f;
    }

    static boolean supportsGestures(String productId) {
        return "067C10".equalsIgnoreCase(productId);
    }

    // ---- 耳机操控（Touch controls）名称与可选功能 ----

    private static final int[] FLAG_ORDER = {512, 4, 1, 32, 64, 8, 16, 8192, 1024, 2048, 4096, 128};
    private static final int[] FLAG_CODE = {0, 1, 3, 5, 6, 11, 12, 17, 7, 10, 13, 8};

    private static int touchSupportMask(String productId, int action) {
        if ("067C10".equalsIgnoreCase(productId)) {
            // OPPO Enco Air4 Pro 各手势支持的功能位图（来自公开机型目录）
            switch (action) {
                case 1: return 516;
                case 2: return 8805;
                case 3: return 8801;
                case 6: return 536;
                default: return -1;
            }
        }
        return -1;
    }

    static final class GestureChoice {
        final int fn;
        final String label;

        GestureChoice(int fn, String label) {
            this.fn = fn;
            this.label = label;
        }
    }

    static List<GestureChoice> gestureChoices(String productId, int deviceType, int button, int action,
                                              int currentFn, List<HeyMelodyProtocol.GestureRecord> all) {
        List<Integer> codes = new ArrayList<>();
        int mask = button == 6 ? -1 : touchSupportMask(productId, action);
        if (mask >= 0) {
            for (int i = 0; i < FLAG_ORDER.length; i++) {
                if ((mask & FLAG_ORDER[i]) != 0) addCode(codes, FLAG_CODE[i]);
            }
        } else if (button == 6) {
            addCode(codes, 0);
            addCode(codes, 28);
            addCode(codes, 29);
        } else {
            int[] generic = {0, 1, 3, 5, 6, 8, 17, 11, 12};
            for (int c : generic) addCode(codes, c);
        }
        if (!codes.contains(currentFn)) addCode(codes, currentFn);
        List<GestureChoice> out = new ArrayList<>();
        for (int code : codes) out.add(new GestureChoice(code, gestureFunctionLabel(code)));
        return out;
    }

    private static void addCode(List<Integer> codes, int code) {
        if (!codes.contains(code)) codes.add(code);
    }

    static String gestureFunctionLabel(int fn) {
        switch (fn) {
            case 0: return "无操作";
            case 1: return "播放/暂停";
            case 3: return "语音助手";
            case 4: return "语音助手";
            case 5: return "上一首";
            case 6: return "下一首";
            case 7: return "音量";
            case 8: return "降噪控制";
            case 10: return "切歌";
            case 11: return "音量 +";
            case 12: return "音量 −";
            case 13: return "切换设备";
            case 17: return "游戏模式";
            case 28: return "拒接来电";
            case 29: return "接听/挂断";
            default: return "功能 " + fn;
        }
    }

    static String gestureSideLabel(int deviceType) {
        switch (deviceType) {
            case 1: return "左耳";
            case 2: return "右耳";
            case 4: return "双耳";
            default: return "设备 " + deviceType;
        }
    }

    static String gestureActionLabel(int button, int action) {
        String act;
        switch (action) {
            case 1: act = "单击"; break;
            case 2: act = "双击"; break;
            case 3: act = "三击"; break;
            case 4: act = "长按"; break;
            case 6: act = "超长按"; break;
            default: act = "动作 " + action; break;
        }
        if (button == 6) return "通话键" + act;
        return act;
    }

    static List<GestureChoice> gestureChoicesForRecord(String productId, HeyMelodyProtocol.GestureRecord record,
                                                      List<HeyMelodyProtocol.GestureRecord> all) {
        return gestureChoices(productId, record.deviceType, record.button, record.action, record.fn, all);
    }

    static String gestureLabelForRecord(String productId, HeyMelodyProtocol.GestureRecord record,
                                        List<HeyMelodyProtocol.GestureRecord> all) {
        String pid = productId == null ? "" : productId.toUpperCase(Locale.ROOT);
        for (GestureChoice c : gestureChoicesForRecord(pid, record, all)) {
            if (c.fn == record.fn) return c.label;
        }
        return gestureFunctionLabel(record.fn);
    }

    /** 供测试和调试使用：当前已知机型映射。 */
    static LinkedHashMap<String, String> knownModels() {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        m.put("067C10", "OPPO Enco Air4 Pro");
        m.put("067410", "OPPO Enco X3");
        m.put("06EC10", "OPPO Enco X4");
        m.put("068C10", "OPPO Enco Free4");
        m.put("065C10", "OPPO Enco Air3 Pro");
        return m;
    }
}
