package com.doubao.sonoflow.app;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 耳机自动识别/自动选择策略（纯 Java，可单测）：
 * 1. 优先选择手机当前已连接音频（A2DP/HEADSET）且受支持的耳机；
 * 2. 其次选择上次连接且仍已配对的设备；
 * 3. 没有历史记录时，若恰好只有一副受支持的已配对耳机，则直接自动连接。
 */
final class HeadsetSelector {
    private HeadsetSelector() {
    }

    /** 按名称判断是否为本 App 支持的耳机，排除 OPPO 手表/手机等非耳机设备。 */
    static boolean isSupportedName(String name) {
        if (name == null) return false;
        String u = name.trim().toUpperCase(Locale.ROOT);
        if (u.isEmpty()) return false;
        // 先排除手表/手机/平板等带 Air 字样的非耳机设备（如 OPPO Pad Air）；按完整单词匹配，避免误伤 HEADPHONE
        if (containsWord(u, "WATCH") || containsWord(u, "PHONE") || containsWord(u, "PAD")
                || containsWord(u, "BOOK") || containsWord(u, "GLASS") || containsWord(u, "TV")) {
            return false;
        }
        if (u.contains("1MORE") || u.contains("SONOFLOW")) return true;
        if (u.contains("ENCO")) return true;
        if (u.contains("OPPO") && (u.contains("AIR") || u.contains("FREE") || u.contains("BUDS")
                || u.contains("EAR") || u.contains("HEADPHONE"))) {
            return true;
        }
        if ((u.contains("ONEPLUS") || u.contains("ONE PLUS") || u.contains("REALME"))
                && (u.contains("BUDS") || u.contains("ENCO") || u.contains("AIR") || u.contains("TWS"))) {
            return true;
        }
        return false;
    }

    private static boolean containsWord(String upper, String word) {
        int from = 0;
        while (true) {
            int i = upper.indexOf(word, from);
            if (i < 0) return false;
            int end = i + word.length();
            boolean left = i == 0 || !Character.isLetterOrDigit(upper.charAt(i - 1));
            boolean right = end == upper.length() || !Character.isLetterOrDigit(upper.charAt(end));
            if (left && right) return true;
            from = i + 1;
        }
    }

    /**
     * 选出自动连接目标地址；没有合适目标时返回 null。
     *
     * @param activeSupportedAddress 当前已连接音频的受支持耳机地址（已过滤），无则 null
     * @param savedAddress           上次连接地址
     * @param savedBonded            上次连接地址是否仍已配对
     * @param bonded                 当前系统已配对设备（地址 -> 名称）
     * @param knownProtocolAddresses 曾识别过协议（proto_* 记录）的地址集合
     */
    static String chooseAutoAddress(String activeSupportedAddress, String savedAddress, boolean savedBonded,
                                    Map<String, String> bonded, Set<String> knownProtocolAddresses) {
        if (activeSupportedAddress != null && !activeSupportedAddress.isEmpty()) {
            return activeSupportedAddress;
        }
        if (savedAddress != null && !savedAddress.isEmpty() && savedBonded) {
            return savedAddress;
        }
        String only = null;
        int count = 0;
        if (bonded != null) {
            for (Map.Entry<String, String> e : bonded.entrySet()) {
                String a = e.getKey();
                if (a == null || a.isEmpty()) continue;
                boolean known = knownProtocolAddresses != null && containsIgnoreCase(knownProtocolAddresses, a);
                if (known || isSupportedName(e.getValue())) {
                    count++;
                    only = a;
                }
            }
        }
        return count == 1 ? only : null;
    }

    static boolean containsIgnoreCase(Iterable<String> values, String target) {
        if (values == null || target == null) return false;
        for (String v : values) {
            if (v != null && v.equalsIgnoreCase(target)) return true;
        }
        return false;
    }
}
