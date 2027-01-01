package com.doubao.sonoflow.app;

import android.webkit.JavascriptInterface;

/** WebView 与 SonoController 之间的 JS 桥（方法在 JavaBridge 线程被调用）。 */
public final class SonoBridge {
    private static final String EMPTY_STATE =
            "{\"connected\":false,\"connecting\":false,\"deviceAddress\":\"\",\"deviceName\":\"\",\"platform\":\"onemore\",\"brand" +
            "\":\"1MORE\",\"model\":\"SonoFlow S\",\"ready\":true,\"battery\":-1,\"batteryLeft\":-1,\"batteryRight\":-1,\"battery" +
            "Case\":-1,\"batteryLeftCharging\":false,\"batteryRightCharging\":false,\"batteryCaseCharging\":false,\"liste" +
            "nMode\":-1,\"ancLevel\":-1,\"connectionMode\":-1,\"gameMode\":-1,\"hiRes\":-1,\"highQualityAudio\":-1,\"spatial\"" +
            ":-1,\"spatialMode\":-1,\"dual\":-1,\"preset\":-1,\"personalNoise\":-1,\"wearDetection\":-1,\"finding\":false,\"eq" +
            "\":null,\"eqPresets\":[],\"peers\":[],\"gestures\":[],\"features\":{\"battery\":{\"style\":\"single\"},\"anc\":{\"leve" +
            "ls\":false},\"spatial\":{\"supported\":true,\"modes\":false},\"audioQuality\":{\"supported\":true,\"type\":\"ldac\"" +
            ",\"label\":\"LDAC\",\"conflictsWithSpatial\":true},\"gameMode\":true,\"equalizer\":{\"presets\":true,\"style\":\"gr" +
            "id\",\"label\":\"风格音效\",\"custom\":true},\"dualDevice\":{\"supported\":true,\"peers\":false},\"gestures\":false,\"fi" +
            "ndEarbuds\":false,\"personalNoise\":false,\"wearDetection\":false,\"guide\":true},\"heroImage\":\"img/headphon" +
            "es.png\",\"firmware\":\"\",\"lastError\":\"\",\"stage\":\"\",\"scanning\":false,\"scanResults\":[],\"bonded\":[],\"logs\"" +
            ":[],\"btEnabled\":true,\"btSupported\":true}";

    private final MainActivity activity;

    SonoBridge(MainActivity activity) {
        this.activity = activity;
    }

    private SonoController controller() {
        return activity.getController();
    }

    @JavascriptInterface
    public String getState() {
        SonoController c = controller();
        return c == null ? EMPTY_STATE : c.buildStateJson();
    }

    @JavascriptInterface
    public void refresh() {
        SonoController c = controller();
        if (c != null) c.refreshAll();
    }

    @JavascriptInterface
    public void connect(String address) {
        SonoController c = controller();
        if (c != null) c.connect(address);
    }

    @JavascriptInterface
    public void connectOrPair(String address) {
        SonoController c = controller();
        if (c != null) c.connectOrPair(address);
    }

    @JavascriptInterface
    public void disconnect() {
        SonoController c = controller();
        if (c != null) c.disconnect();
    }

    @JavascriptInterface
    public void refreshBonded() {
        SonoController c = controller();
        if (c != null) c.refreshBondedAndNotify();
    }

    @JavascriptInterface
    public void startScan() {
        SonoController c = controller();
        if (c != null) c.startScan();
    }

    @JavascriptInterface
    public void stopScan() {
        SonoController c = controller();
        if (c != null) c.stopScan();
    }

    @JavascriptInterface
    public void setListenMode(int mode) {
        SonoController c = controller();
        if (c != null) c.setListenMode(mode);
    }

    @JavascriptInterface
    public void setConnectionMode(int mode) {
        SonoController c = controller();
        if (c != null) c.setConnectionMode(mode);
    }

    @JavascriptInterface
    public void setAncLevel(int level) {
        SonoController c = controller();
        if (c != null) c.setAncLevel(level);
    }

    @JavascriptInterface
    public void setGameMode(boolean on) {
        SonoController c = controller();
        if (c != null) c.setGameMode(on);
    }

    @JavascriptInterface
    public void setHiRes(boolean on) {
        SonoController c = controller();
        if (c != null) c.setHiRes(on);
    }

    @JavascriptInterface
    public void setHighQualityAudio(boolean on) {
        SonoController c = controller();
        if (c != null) c.setHighQualityAudio(on);
    }

    @JavascriptInterface
    public void setSpatial(boolean on) {
        SonoController c = controller();
        if (c != null) c.setSpatial(on);
    }

    @JavascriptInterface
    public void setSpatialMode(int mode) {
        SonoController c = controller();
        if (c != null) c.setSpatialMode(mode);
    }

    @JavascriptInterface
    public void setPersonalNoise(boolean on) {
        SonoController c = controller();
        if (c != null) c.setPersonalNoise(on);
    }

    @JavascriptInterface
    public void setWearDetection(boolean on) {
        SonoController c = controller();
        if (c != null) c.setWearDetection(on);
    }

    @JavascriptInterface
    public void setFindEarbuds(boolean on) {
        SonoController c = controller();
        if (c != null) c.setFindEarbuds(on);
    }

    @JavascriptInterface
    public void setGesture(int deviceType, int button, int action, int fn) {
        SonoController c = controller();
        if (c != null) c.setGesture(deviceType, button, action, fn);
    }

    @JavascriptInterface
    public void setDualDevice(boolean on) {
        SonoController c = controller();
        if (c != null) c.setDualDevice(on);
    }

    @JavascriptInterface
    public void setPreset(int index) {
        SonoController c = controller();
        if (c != null) c.setPreset(index);
    }

    @JavascriptInterface
    public void applyCustomEq(String jsonArray) {
        SonoController c = controller();
        if (c != null) c.applyCustomEq(jsonArray);
    }

    @JavascriptInterface
    public void clearLogs() {
        SonoController c = controller();
        if (c != null) c.clearLogs();
    }

    @JavascriptInterface
    public void copyLogs() {
        SonoController c = controller();
        if (c != null) c.copyLogsToClipboard();
    }

    @JavascriptInterface
    public void openBluetoothSettings() {
        activity.openBluetoothSettings();
    }

    @JavascriptInterface
    public void enableBluetooth() {
        activity.requestEnableBluetooth();
    }

    @JavascriptInterface
    public String getVersion() {
        return "1.5.1";
    }
}