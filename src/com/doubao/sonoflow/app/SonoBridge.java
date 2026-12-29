package com.doubao.sonoflow.app;

import android.webkit.JavascriptInterface;

/** WebView 与 SonoController 之间的 JS 桥（方法在 JavaBridge 线程被调用）。 */
public final class SonoBridge {
    private static final String EMPTY_STATE = "{\"connected\":false,\"connecting\":false,\"deviceAddress\":\"\","
            + "\"deviceName\":\"\",\"battery\":-1,\"listenMode\":-1,\"connectionMode\":-1,\"spatial\":-1,"
            + "\"dual\":-1,\"preset\":-1,\"eq\":null,\"firmware\":\"\",\"lastError\":\"\",\"stage\":\"\","
            + "\"scanning\":false,\"scanResults\":[],\"bonded\":[],\"logs\":[],\"btEnabled\":true,"
            + "\"btSupported\":true}";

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
    public void setSpatial(boolean on) {
        SonoController c = controller();
        if (c != null) c.setSpatial(on);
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
        return "1.4.0";
    }
}