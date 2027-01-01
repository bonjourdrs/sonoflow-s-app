package com.doubao.sonoflow.app;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 耳机自动识别/自动选择策略纯 JVM 自检。 */
public final class HeadsetSelectorCheck {
    private static int passed = 0;

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("FAIL: " + name);
        passed++;
        System.out.println("ok  " + name);
    }

    public static void main(String[] args) {
        check(HeadsetSelector.isSupportedName("1MORE SonoFlow S"), "识别 1MORE SonoFlow S");
        check(HeadsetSelector.isSupportedName("OPPO Enco Air4 Pro"), "识别 OPPO Enco Air4 Pro");
        check(HeadsetSelector.isSupportedName("Enco Free4"), "识别 Enco 系列");
        check(HeadsetSelector.isSupportedName("OnePlus Buds Pro 3"), "识别 OnePlus 耳机");
        check(HeadsetSelector.isSupportedName("OPPO Headphone X"), "排除词不误伤 HEADPHONE");
        check(HeadsetSelector.isSupportedName("realme Buds Air 6"), "识别 realme 耳机");
        check(HeadsetSelector.isSupportedName("realme Buds Air 5 Pro"), "识别 realme Buds Air 5 Pro");
        check(!HeadsetSelector.isSupportedName("OPPO Watch 4 Pro"), "排除 OPPO 手表");
        check(!HeadsetSelector.isSupportedName("OPPO Pad Air"), "排除 OPPO Pad Air 平板");
        check(!HeadsetSelector.isSupportedName("OPPO Pad 4 Pro"), "排除 OPPO Pad 平板");
        check(!HeadsetSelector.isSupportedName("OnePlus Pad Air"), "排除 OnePlus Pad Air 平板");
        check(!HeadsetSelector.isSupportedName("OPPO Find X7"), "排除 OPPO 手机");
        check(!HeadsetSelector.isSupportedName("OnePlus 12"), "排除 OnePlus 手机");
        check(!HeadsetSelector.isSupportedName("AirPods Pro"), "排除其他品牌耳机");
        check(!HeadsetSelector.isSupportedName(""), "空名称不识别");
        check(!HeadsetSelector.isSupportedName(null), "null 名称不识别");

        Map<String, String> bonded = new HashMap<>();
        bonded.put("AA:AA:AA:AA:AA:01", "1MORE SonoFlow S");
        bonded.put("AA:AA:AA:AA:AA:02", "OPPO Enco Air4 Pro");

        check("AA:AA:AA:AA:AA:02".equals(HeadsetSelector.chooseAutoAddress(
                        "AA:AA:AA:AA:AA:02", "AA:AA:AA:AA:AA:01", true, bonded, new HashSet<String>())),
                "当前音频设备优先于上次连接设备");

        check("AA:AA:AA:AA:AA:01".equals(HeadsetSelector.chooseAutoAddress(
                        null, "AA:AA:AA:AA:AA:01", true, bonded, new HashSet<String>())),
                "无当前音频设备时使用上次连接且已配对设备");

        Map<String, String> one = new HashMap<>();
        one.put("AA:AA:AA:AA:AA:02", "OPPO Enco Air4 Pro");
        check("AA:AA:AA:AA:AA:02".equals(HeadsetSelector.chooseAutoAddress(
                        null, "", false, one, new HashSet<String>())),
                "首次使用且仅有一副支持耳机时直接选中");

        Map<String, String> unknownOne = new HashMap<>();
        unknownOne.put("AA:AA:AA:AA:AA:03", "客厅音箱");
        unknownOne.put("AA:AA:AA:AA:AA:04", "办公耳机");
        check("AA:AA:AA:AA:AA:04".equals(HeadsetSelector.chooseAutoAddress(
                        null, "", false, unknownOne, new HashSet<>(Arrays.asList("AA:AA:AA:AA:AA:04")))),
                "仅有一副曾识别协议的耳机时自动选中");

        check(HeadsetSelector.chooseAutoAddress(
                        null, "", false, bonded, new HashSet<String>()) == null,
                "多副支持耳机且无当前音频设备时不盲选");

        check("AA:AA:AA:AA:AA:02".equals(HeadsetSelector.chooseAutoAddress(
                        null, "AA:AA:AA:AA:AA:01", false, one, new HashSet<String>())),
                "上次设备已取消配对时回退到唯一支持设备");

        check(HeadsetSelector.chooseAutoAddress(
                        null, "", false, null, null) == null,
                "无任何配对设备返回 null");

        check(HeadsetSelector.containsIgnoreCase(Arrays.asList("aa:bb"), "AA:BB"), "忽略大小写匹配地址");
        check(!HeadsetSelector.containsIgnoreCase(Arrays.asList("aa:bb"), "CC:DD"), "不匹配不同地址");

        System.out.println("ALL OK (" + passed + " checks)");
    }
}
