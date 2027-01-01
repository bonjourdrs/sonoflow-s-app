package com.doubao.sonoflow.app;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 设备能力配置纯 JVM 自检。 */
public final class DeviceProfileCheck {
    private static int passed = 0;

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("FAIL: " + name);
        passed++;
        System.out.println("ok  " + name);
    }

    private static Set<Integer> codes(List<DeviceProfile.GestureChoice> list) {
        Set<Integer> s = new HashSet<>();
        for (DeviceProfile.GestureChoice c : list) s.add(c.fn);
        return s;
    }

    public static void main(String[] args) {
        DeviceProfile.Features one = DeviceProfile.onemore();
        check(!one.batteryComponents && one.ancLevels == false, "1MORE：单电量、无降噪子档");
        check(one.spatialSupported && !one.spatialModes, "1MORE：空间音效仅开关");
        check(one.highQualitySupported && "ldac".equals(one.highQualityType)
                && "LDAC".equals(one.highQualityLabel) && one.highQualityConflictsWithSpatial, "1MORE：LDAC 与空间互斥");
        check("grid".equals(one.eqStyle) && one.customEq && one.guide, "1MORE：固定预设+自定义 EQ+按键指引");
        check(!one.gestures && !one.findEarbuds && !one.personalNoise && !one.wearDetection, "1MORE：无 OPPO 专属功能");

        DeviceProfile.Features hm = DeviceProfile.heymelody(true, true, true, true, true, true, true, true);
        check(hm.batteryComponents && hm.ancLevels, "OPPO：三电量、降噪子档");
        check(hm.spatialSupported && hm.spatialModes, "OPPO：空间模式子页");
        check(hm.highQualitySupported && "hires".equals(hm.highQualityType)
                && "Hi-Res 模式".equals(hm.highQualityLabel) && !hm.highQualityConflictsWithSpatial, "OPPO：Hi-Res 不强制互斥");
        check("master".equals(hm.eqStyle) && "Enco Master 调音".equals(hm.eqLabel) && !hm.customEq, "OPPO：Enco Master 调音");
        check(hm.dualSupported && hm.dualPeers, "OPPO：双设备与设备列表");
        check(hm.gestures && hm.findEarbuds && hm.personalNoise && hm.wearDetection && !hm.guide, "OPPO：触点/查找/个性化降噪/佩戴检测/无 1MORE 指引");

        DeviceProfile.Features hmMin = DeviceProfile.heymelody(false, false, false, false, false, false, false, false);
        check(!hmMin.spatialSupported && !hmMin.spatialModes && !hmMin.spatialSupported, "OPPO 不支持空间时强制 modes=false");
        check(hmMin.findEarbuds && !hmMin.gestures, "OPPO 查找为通用，操控按型号/回读决定");

        check(DeviceProfile.supportsGestures("067C10"), "Air4 Pro 识别支持耳机操控");
        check(!DeviceProfile.supportsGestures("123456"), "未知型号不假定支持耳机操控");

        List<HeyMelodyProtocol.GestureRecord> all = new ArrayList<>();
        all.add(new HeyMelodyProtocol.GestureRecord(1, 1, 1, 1));
        all.add(new HeyMelodyProtocol.GestureRecord(1, 1, 2, 6));
        all.add(new HeyMelodyProtocol.GestureRecord(1, 1, 3, 5));
        all.add(new HeyMelodyProtocol.GestureRecord(1, 6, 2, 29));

        Set<Integer> c1 = codes(DeviceProfile.gestureChoicesForRecord("067C10", all.get(0), all));
        check(c1.size() == 2 && c1.contains(0) && c1.contains(1), "Air4 Pro 单击：无操作/播放暂停");
        Set<Integer> c2 = codes(DeviceProfile.gestureChoicesForRecord("067C10", all.get(1), all));
        check(c2.equals(new HashSet<>(java.util.Arrays.asList(0, 1, 3, 5, 6, 17))), "Air4 Pro 双击可选功能集合");
        Set<Integer> c3 = codes(DeviceProfile.gestureChoicesForRecord("067C10", all.get(2), all));
        check(c3.equals(new HashSet<>(java.util.Arrays.asList(0, 3, 5, 6, 17))), "Air4 Pro 三击可选功能集合");
        Set<Integer> c6 = codes(DeviceProfile.gestureChoicesForRecord("067C10", all.get(3), all));
        check(c6.equals(new HashSet<>(java.util.Arrays.asList(0, 28, 29))), "通话键可选功能集合");
        check("下一首".equals(DeviceProfile.gestureLabelForRecord("067C10", all.get(1), all)), "当前功能中文名称");
        check("右耳".equals(DeviceProfile.gestureSideLabel(2)) && "超长按".equals(DeviceProfile.gestureActionLabel(1, 6))
                && "通话键双击".equals(DeviceProfile.gestureActionLabel(6, 2)), "侧别/手势名称");

        HeyMelodyProtocol.GestureRecord odd = new HeyMelodyProtocol.GestureRecord(1, 1, 2, 99);
        Set<Integer> generic = codes(DeviceProfile.gestureChoicesForRecord("ABCDEF", odd, all));
        check(generic.contains(99) && generic.contains(8), "未知型号回退选项并保留当前功能");
        check(DeviceProfile.knownModels().get("067C10").equals("OPPO Enco Air4 Pro"), "已知型号表");

        System.out.println("ALL OK (" + passed + " checks)");
    }
}
