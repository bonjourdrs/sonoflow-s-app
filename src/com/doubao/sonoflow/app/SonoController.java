package com.doubao.sonoflow.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SonoFlow S 控制核心：经典蓝牙 RFCOMM（SPP）连接、1MORE 私有帧收发队列、状态维护。
 *
 * 线程模型：
 *  - worker 线程：顺序执行任务队列，一次只发一帧并等待同命令应答（超时 1s），帧间隔 55ms。
 *  - reader 线程：阻塞读 socket，拆帧后放进 incoming 队列交给 worker 处理（含耳机主动上报）。
 *  - main 线程：把状态 JSON / toast 推给 WebView。
 */
final class SonoController {
    interface Listener {
        void onState(String json);

        void onToast(String message);
    }

    private static final String TAG = "SonoController";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final UUID HEYMELODY_UUID = UUID.fromString("0000079A-D102-11E1-9B23-00025B00A5A5");
    private static final int FAMILY_ONEMORE = 0;
    private static final int FAMILY_HEYMELODY = 1;
    private static final int HM_TIMEOUT_MS = 1600;
    private static final String PREFS = "sonoflow";
    private static final String KEY_LAST_ADDRESS = "last_address";
    // 非公开 SDK 常量，但系统 A2DP 服务会发送该广播，动态注册可收到；收不到时仍由 A2DP 连接广播兜底
    private static final String ACTION_A2DP_ACTIVE_DEVICE_CHANGED =
            "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED";

    private static final int MAX_LOGS = 120;
    private static final int CONNECT_RETRY_GAP_MS = 700;
    private static final int WRITE_GAP_MS = 55;
    private static final int REPLY_TIMEOUT_MS = 1500;
    private static final int READBACK_DELAY_MS = 250;
    private static final int BATTERY_POLL_MS = 20000;
    private static final int AUTO_FAIL_COOLDOWN_MS = 30000;

    private final Context context;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;
    private final BluetoothManager bluetoothManager;
    private final SharedPreferences prefs;
    private final Object lock = new Object();
    private final AtomicBoolean stateNotifyPending = new AtomicBoolean(false);

    // ---- 连接 ----
    private volatile BluetoothSocket socket;
    private volatile BluetoothSocket connectingSocket;
    private volatile OutputStream out;
    private volatile boolean connected;
    private volatile boolean connecting;
    private volatile boolean workerRunning = true;
    private volatile boolean shutDown = false;
    private volatile int generation = 0;
    private volatile boolean userDisconnected = false;
    private volatile Runnable reconnectRunnable;
    private volatile Runnable autoDetectRunnable;
    private volatile Runnable autoRetryRunnable;
    private String pinnedManualAddress = "";
    private long lastAutoFailAtMs = 0;
    private String lastAutoFailAddress = "";
    private long lastSwitchToastAtMs = 0;
    private String lastSwitchToastAddress = "";
    private final LinkedHashSet<String> activeAudioCache = new LinkedHashSet<>();
    private String preferredActiveAddress = "";
    private volatile long connectedAtMs = 0;
    private Thread readerThread;

    // ---- 状态（由 lock 保护）----
    private String deviceAddress = "";
    private String deviceName = "";
    private int battery = -1;
    private int listenMode = -1;
    private int connectionMode = -1;
    private int spatial = -1;   // -1 未知, 0 关, 1 开
    private int dual = -1;
    private int preset = -1;
    private int[] eq = null;    // 界面值 0..120，60 = 0dB
    private String firmware = "";
    private String lastError = "";
    private String connectStage = "";
    private boolean scanning = false;
    private final LinkedHashMap<String, String> scanFound = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> bondedMap = new LinkedHashMap<>();
    private final ArrayDeque<String> logs = new ArrayDeque<>();
    private int seq = 0;
    private String pendingBondAddress = null;
    private int listenSeq = 0;
    private boolean listenSyncPending = false;
    private int confirmedListenMode = -1;
    private int confirmedAncLevel = -1;
    private volatile int ancPrioritySeq = 0;

    // ---- OPPO / HeyMelody 状态（同样由 lock 保护）----
    private int family = FAMILY_ONEMORE;
    private int hmSeq = 0;
    private String hmProductId = "";
    private String hmModel = "";
    private int batteryLeft = -1;
    private int batteryRight = -1;
    private int batteryCase = -1;
    private boolean batteryLeftCharging = false;
    private boolean batteryRightCharging = false;
    private boolean batteryCaseCharging = false;
    private int ancLevel = -1;          // 应用内语义子档 4/5/6/7（发送/解析时按机型布局转换）
    private int hmSpatialMode = -1;     // 0x012A 读回的模式；-1 未知/不支持
    private boolean hmNotifyInitialized = false;
    private boolean hmReady = false;
    private boolean hmGestureRetryUsed = false;
    private boolean finding = false;
    private final LinkedHashMap<Integer, Integer> hmFeatures = new LinkedHashMap<>();
    private final List<HeyMelodyProtocol.EqPreset> hmEqPresets = new ArrayList<>();
    private final List<HeyMelodyProtocol.Peer> hmPeers = new ArrayList<>();
    private final List<HeyMelodyProtocol.GestureRecord> hmGestures = new ArrayList<>();
    private final Runnable findTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (lock) {
                if (!finding) return;
                finding = false;
            }
            notifyState();
        }
    };

    // ---- 队列 ----
    private final LinkedBlockingDeque<Task> tasks = new LinkedBlockingDeque<>();
    private final LinkedBlockingQueue<OneMoreProtocol.Frame> incoming = new LinkedBlockingQueue<>();
    private boolean receiverRegistered = false;

    SonoController(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.adapter = BluetoothAdapter.getDefaultAdapter();
        this.bluetoothManager = (BluetoothManager) this.context.getSystemService(Context.BLUETOOTH_SERVICE);
        registerBleReceiver();
        refreshBonded();
        refreshActiveAudioCache();
        Thread worker = new Thread(this::workerLoop, "sono-worker");
        worker.setDaemon(true);
        worker.start();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (workerRunning && connected) {
                    boolean hm;
                    synchronized (lock) {
                        hm = family == FAMILY_HEYMELODY;
                    }
                    tasks.offer(makeRead(hm ? HeyMelodyProtocol.CMD_BATTERY : OneMoreProtocol.CMD_GET_BINAURAL_INFO));
                }
                mainHandler.postDelayed(this, BATTERY_POLL_MS);
            }
        }, BATTERY_POLL_MS);
    }

    // =================== 对外接口 ===================

    void shutdown() {
        shutDown = true;
        workerRunning = false;
        disconnectInternal(false);
        tasks.clear();
        incoming.clear();
        unregisterBleReceiver();
        mainHandler.removeCallbacksAndMessages(null);
        autoDetectRunnable = null;
        autoRetryRunnable = null;
    }

    boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean hasScanPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    void reportNoBluetooth() {
        synchronized (lock) {
            lastError = "此设备不支持蓝牙";
        }
        toast("此设备不支持蓝牙");
        notifyState();
    }

    void autoConnectIfPossible() {
        if (connected || connecting || shutDown || userDisconnected) return;
        refreshActiveAudioCache();
        String active = findActiveSupportedAudioAddress();
        if (active != null) {
            if (isAutoRetryCoolingDown(active)) return;
            log("检测到手机当前音频设备，自动连接 " + active);
            connectInternal(active, false, false);
            return;
        }
        connectSavedInternal(true);
    }

    /** 用户从小组件/磁贴/通知主动点按控制时使用：即使是手动断开后的状态也重新连接当前可用耳机。 */
    boolean forceConnectSaved() {
        if (connected || connecting) return true;
        synchronized (lock) {
            userDisconnected = false;
            pinnedManualAddress = "";
        }
        return connectSavedInternal(false);
    }

    private boolean connectSavedInternal(boolean auto) {
        if (adapter == null || !hasConnectPermission()) return false;
        try {
            if (!adapter.isEnabled()) return false;
        } catch (Exception e) {
            return false;
        }
        String addr = pickAutoConnectAddress();
        if (addr == null || addr.isEmpty()) return false;
        if (!isBondedAddress(addr)) return false;
        if (!isSupportedAddress(addr)) return false;
        if (auto && isAutoRetryCoolingDown(addr)) return false;
        return connectInternal(addr, false, false);
    }

    /** 优先当前正在使用的音频设备，其次上次连接设备，首次使用且仅有一副支持耳机时直接选中。 */
    private String pickAutoConnectAddress() {
        refreshBonded();
        refreshActiveAudioCache();
        String active = findActiveSupportedAudioAddress();
        String saved = prefs.getString(KEY_LAST_ADDRESS, "");
        boolean savedBonded = false;
        Map<String, String> snapshot;
        boolean savedSupported = saved != null && !saved.isEmpty() && isSupportedAddress(saved);
        synchronized (lock) {
            if (savedSupported) {
                savedBonded = HeadsetSelector.containsIgnoreCase(bondedMap.keySet(), saved);
            }
            snapshot = new LinkedHashMap<>(bondedMap);
        }
        return HeadsetSelector.chooseAutoAddress(active, savedSupported ? saved : "",
                savedBonded, snapshot, knownProtocolAddresses());
    }

    private java.util.Set<String> knownProtocolAddresses() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            for (String key : prefs.getAll().keySet()) {
                if (key != null && key.startsWith("proto_") && key.length() > 6) {
                    out.add(key.substring(6).toUpperCase(Locale.ROOT));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 查询当前连接手机 A2DP / HEADSET 的地址；仅在事件或显式刷新时调用，避免状态推送时卡主线程。 */
    private LinkedHashSet<String> queryConnectedAudioAddresses() {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (bluetoothManager == null || adapter == null || !hasConnectPermission()) return out;
        try {
            if (!adapter.isEnabled()) return out;
        } catch (Exception e) {
            return out;
        }
        int[] profiles = {BluetoothProfile.A2DP, BluetoothProfile.HEADSET};
        for (int profile : profiles) {
            try {
                List<BluetoothDevice> list = bluetoothManager.getConnectedDevices(profile);
                if (list == null) continue;
                for (BluetoothDevice d : list) {
                    if (d == null) continue;
                    String a = d.getAddress();
                    if (a != null && !a.isEmpty()) out.add(a);
                }
            } catch (Exception ignored) {
                // 个别系统不支持查询该 profile 时忽略，继续尝试其他方式
            }
        }
        return out;
    }

    private void refreshActiveAudioCache() {
        LinkedHashSet<String> fresh = queryConnectedAudioAddresses();
        synchronized (lock) {
            activeAudioCache.clear();
            activeAudioCache.addAll(fresh);
        }
    }

    private LinkedHashSet<String> activeAudioSnapshot() {
        synchronized (lock) {
            return new LinkedHashSet<>(activeAudioCache);
        }
    }

    private boolean isBondedAddress(String address) {
        if (address == null || address.isEmpty() || adapter == null) return false;
        try {
            BluetoothDevice d = adapter.getRemoteDevice(address);
            return d.getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (Exception e) {
            return false;
        }
    }

    private String findActiveSupportedAudioAddress() {
        LinkedHashSet<String> active;
        String current;
        String preferred;
        synchronized (lock) {
            active = new LinkedHashSet<>(activeAudioCache);
            current = deviceAddress;
            preferred = preferredActiveAddress;
        }
        if (active.isEmpty()) return null;
        if (preferred != null && !preferred.isEmpty() && HeadsetSelector.containsIgnoreCase(active, preferred)
                && isSupportedAddress(preferred) && isBondedAddress(preferred)) {
            return preferred;
        }
        if (current != null && !current.isEmpty() && HeadsetSelector.containsIgnoreCase(active, current)
                && isSupportedAddress(current) && isBondedAddress(current)) {
            return current;
        }
        String saved = prefs.getString(KEY_LAST_ADDRESS, "");
        if (saved != null && !saved.isEmpty() && HeadsetSelector.containsIgnoreCase(active, saved)
                && isSupportedAddress(saved) && isBondedAddress(saved)) {
            return saved;
        }
        for (String a : active) {
            if (isSupportedAddress(a) && isBondedAddress(a)) return a;
        }
        return null;
    }

    private boolean isSupportedAddress(String address) {
        if (address == null || address.isEmpty()) return false;
        try {
            String proto = prefs.getString(protoPrefKey(address), "");
            if ("heymelody".equals(proto) || "onemore".equals(proto)) return true;
            if (adapter == null) return false;
            BluetoothDevice d = adapter.getRemoteDevice(address);
            return HeadsetSelector.isSupportedName(d.getName());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isSupportedDevice(BluetoothDevice d) {
        if (d == null) return false;
        try {
            return isSupportedAddress(d.getAddress());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isAutoRetryCoolingDown(String address) {
        synchronized (lock) {
            return address != null && address.length() > 0
                    && address.equalsIgnoreCase(lastAutoFailAddress)
                    && lastAutoFailAtMs > 0
                    && SystemClock.elapsedRealtime() - lastAutoFailAtMs < AUTO_FAIL_COOLDOWN_MS;
        }
    }

    private void recordAutoShortLivedFailureLocked() {
        lastAutoFailAtMs = SystemClock.elapsedRealtime();
        lastAutoFailAddress = deviceAddress;
        pinnedManualAddress = "";
    }

    /** 延迟检查当前真正连接手机音频的耳机，避免 ACL/A2DP 广播先后到达造成误判。 */
    private void scheduleAutoSelectActive(String reason, String eventAddress, boolean preferEvent, long delayMs) {
        if (shutDown) return;
        if (autoDetectRunnable != null) mainHandler.removeCallbacks(autoDetectRunnable);
        final String why = reason;
        final String eventAddr = eventAddress;
        final boolean prefer = preferEvent;
        final int expectedGen = generation;
        autoDetectRunnable = new Runnable() {
            @Override
            public void run() {
                autoDetectRunnable = null;
                autoSelectActiveHeadset(why, eventAddr, prefer, expectedGen);
            }
        };
        mainHandler.postDelayed(autoDetectRunnable, delayMs);
    }

    private void autoSelectActiveHeadset(String reason, String eventAddress, boolean preferEvent, int expectedGen) {
        if (shutDown) return;
        refreshActiveAudioCache();
        String active = null;
        if (preferEvent && eventAddress != null && !eventAddress.isEmpty()
                && isSupportedAddress(eventAddress)) {
            // 手机音频刚切换到新耳机时，旧耳机可能短暂仍在已连接列表中，先采用本次事件设备
            active = eventAddress;
        }
        if (active == null) active = findActiveSupportedAudioAddress();
        if (active == null && eventAddress != null && !eventAddress.isEmpty()
                && isSupportedAddress(eventAddress)) {
            active = eventAddress;
        }
        if (active == null) return;
        if (!isBondedAddress(active)) return;

        boolean showToast = false;
        String targetName = active;
        synchronized (lock) {
            if (generation != expectedGen) return; // 已被新的连接/断开操作取代
            if (userDisconnected) return;          // 用户手动断开后，自动广播不偷偷重连
            if (connected && active.equalsIgnoreCase(deviceAddress)) return;
            if (connecting && active.equalsIgnoreCase(deviceAddress)) return;
            if ("系统媒体输出已切换".equals(reason) && !pinnedManualAddress.isEmpty()
                    && !active.equalsIgnoreCase(pinnedManualAddress)) {
                // 只有系统媒体输出真正切走才解除手动选择保护；普通音频连接广播不打断用户刚选的耳机
                pinnedManualAddress = "";
            }
            if (!pinnedManualAddress.isEmpty() && (connected || connecting)
                    && pinnedManualAddress.equalsIgnoreCase(deviceAddress)
                    && !active.equalsIgnoreCase(pinnedManualAddress)) {
                return;
            }
            if (isAutoRetryCoolingDown(active)) return;
            long now = SystemClock.elapsedRealtime();
            showToast = connected && !active.equalsIgnoreCase(deviceAddress)
                    && !(active.equalsIgnoreCase(lastSwitchToastAddress)
                    && now - lastSwitchToastAtMs < 10000);
            if (showToast) {
                lastSwitchToastAtMs = now;
                lastSwitchToastAddress = active;
            }
        }
        try {
            BluetoothDevice d = adapter == null ? null : adapter.getRemoteDevice(active);
            String n = d == null ? null : d.getName();
            if (n != null && !n.trim().isEmpty()) targetName = n;
        } catch (Exception ignored) {
        }
        log("自动识别到当前耳机 " + targetName + "（" + reason + "），切换控制通道");
        if (showToast) toast("已识别到 " + targetName + "，正在切换…");
        connectInternal(active, true, false);
    }

    boolean isConnectedNow() {
        return connected;
    }

    boolean isConnectingNow() {
        return connecting;
    }

    int getListenModeCached() {
        synchronized (lock) {
            return listenMode;
        }
    }

    int getConnectionModeCached() {
        synchronized (lock) {
            return connectionMode;
        }
    }

    int getSpatialCached() {
        synchronized (lock) {
            return spatial;
        }
    }

    private static String protoPrefKey(String address) {
        return "proto_" + (address == null ? "" : address.toUpperCase(Locale.ROOT));
    }

    /** 按已保存协议或设备名判断使用 1MORE 还是 HeyMelody 协议。需持有 lock。 */
    private int resolveFamilyLocked(String address, String name) {
        String saved = prefs.getString(protoPrefKey(address), "");
        if ("heymelody".equals(saved)) return FAMILY_HEYMELODY;
        if ("onemore".equals(saved)) return FAMILY_ONEMORE;
        return HeyMelodyProtocol.looksLikeOppo(name) ? FAMILY_HEYMELODY : FAMILY_ONEMORE;
    }

    private boolean isHmFamily() {
        synchronized (lock) {
            return family == FAMILY_HEYMELODY;
        }
    }

    private void resetHmStateLocked() {
        listenSeq++;
        listenSyncPending = false;
        confirmedListenMode = -1;
        confirmedAncLevel = -1;
        hmSeq = 0;
        hmProductId = "";
        hmModel = "";
        batteryLeft = -1;
        batteryRight = -1;
        batteryCase = -1;
        batteryLeftCharging = false;
        batteryRightCharging = false;
        batteryCaseCharging = false;
        ancLevel = -1;
        hmSpatialMode = -1;
        hmNotifyInitialized = false;
        hmReady = false;
        hmGestureRetryUsed = false;
        finding = false;
        mainHandler.removeCallbacks(findTimeoutRunnable);
        hmFeatures.clear();
        hmEqPresets.clear();
        hmPeers.clear();
        hmGestures.clear();
    }

    private boolean hasFeatureLocked(int id) {
        return hmFeatures.containsKey(id);
    }

    /** 返回 0/1；设备未报告或值不是明确的 0/1 时返回 -1。 */
    private int featureValueLocked(int id) {
        Integer v = hmFeatures.get(id);
        if (v == null) return -1;
        if (v == 0) return 0;
        if (v == 1) return 1;
        return -1;
    }

    private int gameFeatureIdLocked() {
        if (hasFeatureLocked(HeyMelodyProtocol.FEATURE_GAME_MAIN)) return HeyMelodyProtocol.FEATURE_GAME_MAIN;
        if (hasFeatureLocked(HeyMelodyProtocol.FEATURE_GAME_LEGACY)) return HeyMelodyProtocol.FEATURE_GAME_LEGACY;
        return -1;
    }

    /** 由 OPPO 原始字段推导出与 1MORE 共用的 listenMode/spatial/connectionMode/dual/battery。 */
    private void recomputeHmDerivedLocked() {
        int sp = -1;
        if (hmSpatialMode >= 0) {
            sp = hmSpatialMode > 0 ? 1 : 0;
        } else if (hasFeatureLocked(HeyMelodyProtocol.FEATURE_SPATIAL_LEGACY)) {
            sp = featureValueLocked(HeyMelodyProtocol.FEATURE_SPATIAL_LEGACY);
        }
        spatial = sp;

        int gameId = gameFeatureIdLocked();
        int game = gameId >= 0 ? featureValueLocked(gameId) : -1;
        int hires = featureValueLocked(HeyMelodyProtocol.FEATURE_HIRES);
        if (hires == 1) connectionMode = 2;
        else if (game == 1) connectionMode = 1;
        else if (hasFeatureLocked(HeyMelodyProtocol.FEATURE_HIRES)
                || hasFeatureLocked(HeyMelodyProtocol.FEATURE_GAME_MAIN)
                || hasFeatureLocked(HeyMelodyProtocol.FEATURE_GAME_LEGACY)
                || hmReady) connectionMode = 0;
        else connectionMode = -1;

        dual = featureValueLocked(HeyMelodyProtocol.FEATURE_DUAL);

        int mainBattery = -1;
        if (batteryLeft >= 0) mainBattery = batteryLeft;
        if (batteryRight >= 0) mainBattery = mainBattery < 0 ? batteryRight : Math.min(mainBattery, batteryRight);
        if (mainBattery < 0) mainBattery = batteryCase;
        battery = mainBattery;
    }

    private HeyMelodyProtocol.AncLayout hmAncLayoutLocked() {
        return HeyMelodyProtocol.ancLayoutFor(hmProductId, deviceName);
    }

    private void applyHmAncIndexLocked(int idx) {
        if (idx < 0) return;
        HeyMelodyProtocol.AncLayout layout = hmAncLayoutLocked();
        int mode = layout.listenModeForIndex(idx);
        if (mode < 0) return;
        listenMode = mode;
        ancLevel = mode == 1 ? layout.levelForIndex(idx) : -1;
        confirmedListenMode = listenMode;
        confirmedAncLevel = ancLevel;
    }

    private void applyHmEqCurrentLocked(int id) {
        if (id < 0) return;
        preset = id;
        for (HeyMelodyProtocol.EqPreset p : hmEqPresets) {
            p.selected = p.id == id;
        }
    }

    private void applyHmBatteryLocked(HeyMelodyProtocol.Battery b) {
        if (b == null) return;
        batteryLeft = b.left;
        batteryRight = b.right;
        batteryCase = b.batteryCase;
        batteryLeftCharging = b.leftCharging;
        batteryRightCharging = b.rightCharging;
        batteryCaseCharging = b.caseCharging;
        recomputeHmDerivedLocked();
    }

    void connect(String address) {
        connectInternal(address, false, true);
    }

    private boolean connectInternal(String address, boolean allowReplaceConnecting, boolean manual) {
        if (address == null || address.isEmpty()) return false;
        if (adapter == null) {
            toast("此设备不支持蓝牙");
            return false;
        }
        if (!hasConnectPermission()) {
            toast("缺少蓝牙权限，请先授权");
            return false;
        }
        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(address);
        } catch (Exception e) {
            toast("设备地址无效");
            return false;
        }
        try {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (Exception ignored) {
        }
        String name = null;
        try {
            name = dev.getName();
        } catch (Exception ignored) {
        }
        BluetoothSocket old;
        BluetoothSocket oldConnecting;
        int myGen;
        String displayName;
        synchronized (lock) {
            if (!manual && userDisconnected) return false; // 自动路径绝不覆盖用户手动断开
            if (connecting && !allowReplaceConnecting) {
                if (manual) toast("正在连接中，请稍候…");
                return false;
            }
            if (manual) {
                pinnedManualAddress = address;
                lastAutoFailAtMs = 0;
                lastAutoFailAddress = "";
            } else if (!address.equalsIgnoreCase(pinnedManualAddress)) {
                pinnedManualAddress = "";
            }
            int resolvedFamily = resolveFamilyLocked(address, name);
            myGen = ++generation;
            old = socket;
            oldConnecting = connectingSocket;
            connectingSocket = null;
            socket = null;
            out = null;
            connected = false;
            connecting = true;
            family = resolvedFamily;
            deviceAddress = address;
            deviceName = (name != null && !name.isEmpty()) ? name
                    : (resolvedFamily == FAMILY_HEYMELODY
                    ? HeyMelodyProtocol.FALLBACK_DEVICE_NAME : "1MORE SonoFlow S");
            displayName = deviceName;
            lastError = "";
            connectStage = "正在准备连接…";
            battery = -1;
            listenMode = -1;
            connectionMode = -1;
            spatial = -1;
            dual = -1;
            preset = -1;
            eq = null;
            firmware = "";
            resetHmStateLocked();
            if (resolvedFamily == FAMILY_HEYMELODY) hmModel = HeyMelodyProtocol.guessModel(name);
            scanning = false;
            seq = 0;
            userDisconnected = false;
            // 连接判定、状态修改与队列清空在同一把锁内完成，避免与断开/自动任务交错
            tasks.clear();
            incoming.clear();
            tasks.offer(Task.connect(address, myGen));
        }
        closeQuietly(old);
        closeQuietly(oldConnecting);
        cancelPendingReconnect();
        cancelPendingAutoRetry();
        log("准备连接 " + displayName + " (" + address + ")");
        notifyState();
        return true;
    }

    void disconnect() {
        disconnectInternal(true);
    }

    /** 停止前台服务用：断开链路但不把状态标记为用户主动断开，下次打开 App 仍可自动重连。 */
    void disconnectForBackgroundStop() {
        disconnectInternal(false);
    }

    private void disconnectInternal(boolean notify) {
        BluetoothSocket s;
        BluetoothSocket cs;
        synchronized (lock) {
            generation++;
            s = socket;
            socket = null;
            out = null;
            connected = false;
            connecting = false;
            cs = connectingSocket;
            connectingSocket = null;
            battery = -1;
            listenMode = -1;
            connectionMode = -1;
            spatial = -1;
            dual = -1;
            preset = -1;
            eq = null;
            firmware = "";
            resetHmStateLocked();
            lastError = "";
            connectStage = "";
            pinnedManualAddress = "";
            if (notify) userDisconnected = true; // 手动断开：禁止任何自动路径重连
            tasks.clear();
            incoming.clear();
            if (autoDetectRunnable != null) {
                mainHandler.removeCallbacks(autoDetectRunnable);
                autoDetectRunnable = null;
            }
        }
        closeQuietly(s);
        closeQuietly(cs);
        cancelPendingReconnect(); // 用户手动断开 / 关闭：取消尚未触发的自动重连
        cancelPendingAutoRetry();
        if (notify) {
            log("已断开连接");
            notifyState();
        }
    }

    private void cancelPendingReconnect() {
        Runnable r = reconnectRunnable;
        reconnectRunnable = null;
        if (r != null) mainHandler.removeCallbacks(r);
    }

    private void cancelPendingAutoRetry() {
        Runnable r = autoRetryRunnable;
        autoRetryRunnable = null;
        if (r != null) mainHandler.removeCallbacks(r);
    }

    /** 连接刚建立就被耳机断开（多被官方 App 占用）时，冷却结束后再自动试一次。 */
    private void scheduleAutoRetryAfterCooldown() {
        if (shutDown) return;
        cancelPendingAutoRetry();
        Runnable r = () -> {
            autoRetryRunnable = null;
            if (shutDown || connected || connecting || userDisconnected) return;
            autoConnectIfPossible();
        };
        autoRetryRunnable = r;
        mainHandler.postDelayed(r, AUTO_FAIL_COOLDOWN_MS + 250);
    }

    void refreshAll() {
        if (!requireConnected()) return;
        if (isHmFamily()) {
            offerReads(new int[]{
                    HeyMelodyProtocol.CMD_BATTERY,
                    HeyMelodyProtocol.CMD_ANC,
                    HeyMelodyProtocol.CMD_FEATURES,
                    HeyMelodyProtocol.CMD_SPATIAL,
                    HeyMelodyProtocol.CMD_EQ_CURRENT,
                    HeyMelodyProtocol.CMD_EQ_ALL,
                    HeyMelodyProtocol.CMD_PEERS,
                    HeyMelodyProtocol.CMD_GESTURES,
                    HeyMelodyProtocol.CMD_VERSION
            });
            return;
        }
        offerReads(new int[]{
                OneMoreProtocol.CMD_GET_BINAURAL_INFO,
                OneMoreProtocol.CMD_GET_LISTEN_MODE,
                OneMoreProtocol.CMD_GET_CONNECTION_MODE,
                OneMoreProtocol.CMD_GET_DUAL_DEVICE,
                OneMoreProtocol.CMD_GET_SPATIAL_AUDIO,
                OneMoreProtocol.CMD_GET_PRESET_SOUND,
                OneMoreProtocol.CMD_GET_EQ_PARAMETERS
        });
    }

    void refreshBondedAndNotify() {
        refreshBonded();
        refreshActiveAudioCache();
        notifyState();
    }

    /** App 回到前台（含从系统设置/权限页返回）：刷新已配对列表与蓝牙状态，必要时自动连接已保存/当前设备。 */
    void onHostResume() {
        refreshBonded();
        refreshActiveAudioCache();
        notifyState();
        if (!connected && !connecting && !userDisconnected) autoConnectIfPossible();
    }

    void startScan() {
        if (adapter == null) {
            toast("此设备不支持蓝牙");
            return;
        }
        if (!hasScanPermission() || !hasConnectPermission()) {
            toast("缺少蓝牙/定位权限，请先授权");
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                toast("请先开启蓝牙");
                return;
            }
            synchronized (lock) {
                scanFound.clear();
                scanning = true;
            }
            notifyState();
            if (adapter.isDiscovering()) {
                // cancelDiscovery 是异步的，立刻 startDiscovery 往往返回 false；稍等再启动
                adapter.cancelDiscovery();
                mainHandler.postDelayed(this::beginDiscovery, 350);
                return;
            }
            beginDiscovery();
        } catch (SecurityException e) {
            synchronized (lock) {
                scanning = false;
            }
            toast("缺少蓝牙权限，请先授权");
            notifyState();
        } catch (Exception e) {
            synchronized (lock) {
                scanning = false;
            }
            toast("搜索失败：" + e.getMessage());
            notifyState();
        }
    }

    private void beginDiscovery() {
        if (shutDown || adapter == null) return;
        boolean ok = false;
        try {
            if (adapter.isEnabled()) ok = adapter.startDiscovery();
        } catch (Exception e) {
            log("启动搜索异常: " + e.getMessage());
        }
        if (!ok) {
            synchronized (lock) {
                scanning = false;
            }
            toast("启动搜索失败，请稍后重试");
            notifyState();
        }
    }

    void stopScan() {
        try {
            if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (Exception ignored) {
        }
        synchronized (lock) {
            scanning = false;
        }
        notifyState();
    }

    /** 已配对直接连；未配对先 createBond，配对成功后自动连接（见广播接收器）。 */
    void connectOrPair(String address) {
        if (address == null || address.isEmpty()) return;
        if (adapter == null) {
            toast("此设备不支持蓝牙");
            return;
        }
        if (!hasConnectPermission()) {
            toast("缺少蓝牙权限，请先授权");
            return;
        }
        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(address);
        } catch (Exception e) {
            toast("设备地址无效");
            return;
        }
        int bond;
        try {
            bond = dev.getBondState();
        } catch (Exception e) {
            bond = BluetoothDevice.BOND_NONE;
        }
        if (bond == BluetoothDevice.BOND_BONDED) {
            String nm = null;
            try {
                nm = dev.getName();
            } catch (Exception ignored) {
            }
            toast("正在连接 " + (nm != null && !nm.isEmpty() ? nm : "耳机") + "…");
            connect(address);
            return;
        }
        try {
            synchronized (lock) {
                pendingBondAddress = address;
            }
            boolean started = dev.createBond();
            if (started) {
                toast("已发起配对，请在系统弹窗中确认，配对成功后会自动连接");
            } else {
                synchronized (lock) {
                    pendingBondAddress = null;
                }
                toast("发起配对失败，请到系统蓝牙设置中手动配对");
            }
        } catch (Exception e) {
            synchronized (lock) {
                pendingBondAddress = null;
            }
            toast("发起配对失败：" + e.getMessage());
        }
    }

    void setListenMode(int mode) {
        if (mode != OneMoreProtocol.LISTEN_OFF && mode != OneMoreProtocol.LISTEN_ANC
                && mode != OneMoreProtocol.LISTEN_TRANSPARENT) {
            return;
        }
        if (!requireConnected()) return;
        final boolean hm = isHmFamily();
        final int token;
        final int hmIndex;
        final int hmLevel;
        synchronized (lock) {
            if (hm) {
                HeyMelodyProtocol.AncLayout layout = hmAncLayoutLocked();
                hmIndex = layout.mainIndex(mode);
                if (hmIndex < 0) return;
                // 例如 realme 没有独立“普通 ANC”位，主「降噪」落在深度档；OPPO 主模式没有子档。
                hmLevel = mode == 1 ? layout.levelForIndex(hmIndex) : -1;
                if (listenMode == mode && ancLevel == hmLevel) return;
            } else {
                if (listenMode == mode) return;
                hmIndex = -1;
                hmLevel = -1;
            }
            token = ++listenSeq;
            listenMode = mode;
            if (hm) ancLevel = hmLevel;
            listenSyncPending = true;
        }
        // 先在界面立即响应，再等耳机确认；拒绝、超时或断开时回滚
        notifyState();
        Task t;
        if (hm) {
            t = makeWrite(HeyMelodyProtocol.CMD_SET_ANC, HeyMelodyProtocol.setAnc(hmIndex), "切换降噪模式",
                    HM_TIMEOUT_MS, new int[]{HeyMelodyProtocol.CMD_ANC});
        } else {
            t = makeWrite(OneMoreProtocol.CMD_SET_LISTEN_MODE, new byte[]{(byte) mode}, "切换降噪模式",
                    REPLY_TIMEOUT_MS, new int[]{OneMoreProtocol.CMD_GET_LISTEN_MODE});
        }
        t.coalesceKey = "anc";
        t.onAck = () -> {
            boolean applied = false;
            synchronized (lock) {
                // 即使已是旧 token，耳机确实执行了这次写，也要记为“最后确认值”，供后续失败回滚
                confirmedListenMode = mode;
                if (hm) confirmedAncLevel = hmLevel;
                if (token == listenSeq) {
                    listenMode = mode;
                    if (hm) ancLevel = hmLevel;
                    listenSyncPending = false;
                    applied = true;
                }
            }
            if (applied) notifyState();
        };
        t.onFail = () -> {
            boolean rolledBack = false;
            synchronized (lock) {
                if (token == listenSeq) {
                    // 回滚到耳机最后确认过的模式，而不是上一次未确认的乐观中间态
                    listenMode = confirmedListenMode;
                    if (hm) ancLevel = confirmedAncLevel;
                    listenSyncPending = false;
                    rolledBack = true;
                }
            }
            if (rolledBack) notifyState();
        };
        enqueueListenTask(t, hm);
    }

    /** 通用连接模式入口：1MORE 直接写连接模式，OPPO 映射到 Hi-Res / 游戏模式。 */
    void setConnectionMode(int mode) {
        if (mode != OneMoreProtocol.CONN_STANDARD && mode != OneMoreProtocol.CONN_GAME
                && mode != OneMoreProtocol.CONN_LDAC) {
            return;
        }
        if (!requireConnected()) return;
        if (isHmFamily()) {
            hmSetConnectionMode(mode);
            return;
        }
        setOneMoreConnectionMode(mode);
    }

    private void setOneMoreConnectionMode(int mode) {
        synchronized (lock) {
            if (mode == OneMoreProtocol.CONN_LDAC && spatial == 1) {
                toast("请先关闭空间音效，空间音效与 LDAC 不可同时开启");
                return;
            }
        }
        String label;
        if (mode == OneMoreProtocol.CONN_LDAC) label = "开启 LDAC";
        else if (mode == OneMoreProtocol.CONN_GAME) label = "开启游戏模式";
        else label = "关闭游戏模式/LDAC";
        Task t = makeWrite(OneMoreProtocol.CMD_SET_CONNECTION_MODE, new byte[]{(byte) mode}, label,
                REPLY_TIMEOUT_MS, new int[]{OneMoreProtocol.CMD_GET_CONNECTION_MODE, OneMoreProtocol.CMD_GET_SPATIAL_AUDIO});
        t.onAck = () -> {
            synchronized (lock) {
                connectionMode = mode;
            }
            notifyState();
            if (mode == OneMoreProtocol.CONN_STANDARD) {
                toast("已切回标准连接模式");
            } else {
                toast("已切换连接模式；耳机若短暂断开蓝牙，重新连上后会自动恢复控制");
            }
        };
        tasks.offer(t);
    }

    void setSpatial(boolean on) {
        setSpatialMode(on ? 1 : 0);
    }

    /** 通用空间音效入口：mode 0 关 / 1 开（固定）/ 2 头部跟踪（仅支持模式子页的机型）。 */
    void setSpatialMode(int mode) {
        if (mode < 0 || mode > 2) return;
        if (!requireConnected()) return;
        if (isHmFamily()) {
            hmSetSpatialMode(mode);
            return;
        }
        if (mode == 2) {
            toast("当前耳机不支持头部跟踪空间音效");
            return;
        }
        setOneMoreSpatial(mode == 1);
    }

    private void setOneMoreSpatial(boolean on) {
        synchronized (lock) {
            if (on && connectionMode == OneMoreProtocol.CONN_LDAC) {
                toast("请先关闭 LDAC，空间音效与 LDAC 不可同时开启");
                return;
            }
        }
        Task t = makeWrite(OneMoreProtocol.CMD_SET_SPATIAL_AUDIO, new byte[]{(byte) (on ? 1 : 0)},
                on ? "开启空间音效" : "关闭空间音效", REPLY_TIMEOUT_MS,
                new int[]{OneMoreProtocol.CMD_GET_SPATIAL_AUDIO, OneMoreProtocol.CMD_GET_CONNECTION_MODE});
        t.onAck = () -> {
            synchronized (lock) {
                spatial = on ? 1 : 0;
            }
            notifyState();
        };
        tasks.offer(t);
    }

    void setDualDevice(boolean on) {
        if (!requireConnected()) return;
        if (isHmFamily()) {
            boolean supported;
            synchronized (lock) {
                supported = hasFeatureLocked(HeyMelodyProtocol.FEATURE_DUAL);
            }
            if (!supported) {
                toast("当前耳机未报告双设备连接开关");
                return;
            }
            setHmFeature(HeyMelodyProtocol.FEATURE_DUAL, on, on ? "开启双设备连接" : "关闭双设备连接");
            return;
        }
        Task t = makeWrite(OneMoreProtocol.CMD_SET_DUAL_DEVICE, new byte[]{(byte) (on ? 1 : 0)},
                on ? "开启双设备连接" : "关闭双设备连接", REPLY_TIMEOUT_MS,
                new int[]{OneMoreProtocol.CMD_GET_DUAL_DEVICE});
        t.onAck = () -> {
            synchronized (lock) {
                dual = on ? 1 : 0;
            }
            notifyState();
        };
        tasks.offer(t);
    }

    private static String ancLevelName(int level) {
        if (level == HeyMelodyProtocol.ANC_SMART) return "智能动态";
        if (level == HeyMelodyProtocol.ANC_DEEP) return "深度降噪";
        if (level == HeyMelodyProtocol.ANC_MEDIUM) return "中度降噪";
        if (level == HeyMelodyProtocol.ANC_LIGHT) return "轻度降噪";
        return "降噪档位";
    }

    /** HeyMelody 耳机：选择降噪子档（智能动态/深度/中度/轻度）。 */
    void setAncLevel(int level) {
        if (level != HeyMelodyProtocol.ANC_SMART && level != HeyMelodyProtocol.ANC_DEEP
                && level != HeyMelodyProtocol.ANC_MEDIUM && level != HeyMelodyProtocol.ANC_LIGHT) {
            return;
        }
        if (!requireConnected()) return;
        if (!isHmFamily()) return;
        final int token;
        final int sendIndex;
        synchronized (lock) {
            sendIndex = hmAncLayoutLocked().subIndex(level);
            if (sendIndex < 0) return;
            if (listenMode == 1 && ancLevel == level) return;
            token = ++listenSeq;
            listenMode = 1;
            ancLevel = level;
            listenSyncPending = true;
        }
        notifyState();
        Task t = makeWrite(HeyMelodyProtocol.CMD_SET_ANC, HeyMelodyProtocol.setAnc(sendIndex),
                "切换至" + ancLevelName(level), HM_TIMEOUT_MS, new int[]{HeyMelodyProtocol.CMD_ANC});
        t.coalesceKey = "anc";
        t.onAck = () -> {
            boolean applied = false;
            synchronized (lock) {
                confirmedListenMode = 1;
                confirmedAncLevel = level;
                if (token == listenSeq) {
                    listenMode = 1;
                    ancLevel = level;
                    listenSyncPending = false;
                    applied = true;
                }
            }
            if (applied) notifyState();
        };
        t.onFail = () -> {
            boolean rolledBack = false;
            synchronized (lock) {
                if (token == listenSeq) {
                    listenMode = confirmedListenMode;
                    ancLevel = confirmedAncLevel;
                    listenSyncPending = false;
                    rolledBack = true;
                }
            }
            if (rolledBack) notifyState();
        };
        enqueueListenTask(t, true);
    }

    private void setHmFeature(int featureId, boolean on, String label) {
        Task t = makeWrite(HeyMelodyProtocol.CMD_SET_FEATURE, HeyMelodyProtocol.setFeature(featureId, on), label,
                HM_TIMEOUT_MS, new int[]{HeyMelodyProtocol.CMD_FEATURES});
        t.onAck = () -> {
            synchronized (lock) {
                hmFeatures.put(featureId, on ? 1 : 0);
                recomputeHmDerivedLocked();
            }
            notifyState();
        };
        tasks.offer(t);
    }

    /** 通用游戏模式入口。 */
    void setGameMode(boolean on) {
        if (!requireConnected()) return;
        if (!isHmFamily()) {
            setOneMoreConnectionMode(on ? OneMoreProtocol.CONN_GAME : OneMoreProtocol.CONN_STANDARD);
            return;
        }
        int id;
        synchronized (lock) {
            id = gameFeatureIdLocked();
        }
        if (id < 0) {
            toast("当前耳机未报告游戏模式开关");
            return;
        }
        setHmFeature(id, on, on ? "开启游戏模式" : "关闭游戏模式");
    }

    /** 通用高清音频入口：1MORE 为 LDAC，OPPO 为 Hi-Res 模式。 */
    void setHighQualityAudio(boolean on) {
        if (!requireConnected()) return;
        if (!isHmFamily()) {
            boolean already;
            synchronized (lock) {
                already = on ? connectionMode == OneMoreProtocol.CONN_LDAC
                        : connectionMode != OneMoreProtocol.CONN_LDAC;
            }
            if (already) return;
            setOneMoreConnectionMode(on ? OneMoreProtocol.CONN_LDAC : OneMoreProtocol.CONN_STANDARD);
            return;
        }
        boolean supported;
        String qualityLabel;
        synchronized (lock) {
            supported = hasFeatureLocked(HeyMelodyProtocol.FEATURE_HIRES);
            qualityLabel = HeyMelodyProtocol.isRealme(hmProductId, deviceName) ? "LDAC" : "Hi-Res 模式";
        }
        if (!supported) {
            toast("当前耳机未报告 " + qualityLabel + " 开关");
            return;
        }
        setHmFeature(HeyMelodyProtocol.FEATURE_HIRES, on,
                (on ? "开启 " : "关闭 ") + qualityLabel);
    }

    void setHiRes(boolean on) {
        setHighQualityAudio(on);
    }

    private void hmSetConnectionMode(int mode) {
        if (mode == OneMoreProtocol.CONN_LDAC) {
            setHighQualityAudio(true);
            return;
        }
        if (mode == OneMoreProtocol.CONN_GAME) {
            setGameMode(true);
            return;
        }
        boolean hiresOn, gameOn, gameSupported;
        synchronized (lock) {
            hiresOn = featureValueLocked(HeyMelodyProtocol.FEATURE_HIRES) == 1;
            int gameId = gameFeatureIdLocked();
            gameSupported = gameId >= 0;
            gameOn = gameSupported && featureValueLocked(gameId) == 1;
        }
        // 标准模式：Hi-Res 与游戏模式同时为 1 时两者都要关闭
        if (hiresOn) setHighQualityAudio(false);
        if (gameOn) setGameMode(false);
        if (!hiresOn && !gameOn && gameSupported) toast("当前已是标准连接模式");
    }

    private void hmSetSpatialMode(int mode) {
        boolean modern, legacy;
        synchronized (lock) {
            modern = hmSpatialMode >= 0;
            legacy = !modern && hasFeatureLocked(HeyMelodyProtocol.FEATURE_SPATIAL_LEGACY);
        }
        String label = mode == 0 ? "关闭空间音效" : (mode == 2 ? "切换头部跟踪空间音效" : "切换固定空间音效");
        if (modern) {
            Task t = makeWrite(HeyMelodyProtocol.CMD_SET_SPATIAL, HeyMelodyProtocol.setSpatialMode(mode),
                    label, HM_TIMEOUT_MS, new int[]{HeyMelodyProtocol.CMD_SPATIAL});
            t.onAck = () -> {
                synchronized (lock) {
                    hmSpatialMode = mode;
                    recomputeHmDerivedLocked();
                }
                notifyState();
            };
            tasks.offer(t);
        } else if (legacy) {
            if (mode == 2) {
                toast("当前耳机不支持头部跟踪空间音效");
                return;
            }
            boolean on = mode == 1;
            Task t = makeWrite(HeyMelodyProtocol.CMD_SET_FEATURE,
                    HeyMelodyProtocol.setFeature(HeyMelodyProtocol.FEATURE_SPATIAL_LEGACY, on),
                    on ? "开启空间音效" : "关闭空间音效", HM_TIMEOUT_MS, new int[]{HeyMelodyProtocol.CMD_FEATURES});
            t.onAck = () -> {
                synchronized (lock) {
                    hmFeatures.put(HeyMelodyProtocol.FEATURE_SPATIAL_LEGACY, on ? 1 : 0);
                    recomputeHmDerivedLocked();
                }
                notifyState();
            };
            tasks.offer(t);
        } else {
            toast("当前耳机未报告空间音效支持");
        }
    }

    void setPersonalNoise(boolean on) {
        if (!requireConnected()) return;
        if (!isHmFamily()) {
            toast("当前耳机不支持个性化降噪");
            return;
        }
        boolean supported;
        synchronized (lock) {
            supported = hasFeatureLocked(HeyMelodyProtocol.FEATURE_PERSONAL_NOISE);
        }
        if (!supported) {
            toast("当前耳机未报告个性化降噪开关");
            return;
        }
        setHmFeature(HeyMelodyProtocol.FEATURE_PERSONAL_NOISE, on,
                on ? "开启个性化降噪" : "关闭个性化降噪");
    }

    void setWearDetection(boolean on) {
        if (!requireConnected()) return;
        if (!isHmFamily()) {
            toast("当前耳机不支持佩戴检测");
            return;
        }
        boolean supported;
        synchronized (lock) {
            supported = hasFeatureLocked(HeyMelodyProtocol.FEATURE_WEAR_DETECTION);
        }
        if (!supported) {
            toast("当前耳机未报告佩戴检测开关");
            return;
        }
        setHmFeature(HeyMelodyProtocol.FEATURE_WEAR_DETECTION, on,
                on ? "开启佩戴检测" : "关闭佩戴检测");
    }

    void setFindEarbuds(boolean on) {
        if (!requireConnected()) return;
        if (!isHmFamily()) {
            toast("当前耳机不支持查找耳机");
            return;
        }
        Task t = makeWrite(HeyMelodyProtocol.CMD_FIND, HeyMelodyProtocol.findEarbuds(on),
                on ? "查找耳机" : "停止查找耳机", HM_TIMEOUT_MS, null);
        t.onAck = () -> {
            synchronized (lock) {
                finding = on;
            }
            mainHandler.removeCallbacks(findTimeoutRunnable);
            if (on) mainHandler.postDelayed(findTimeoutRunnable, 50000);
            notifyState();
        };
        tasks.offer(t);
    }

    void setGesture(int deviceType, int button, int action, int fn) {
        if (!requireConnected()) return;
        if (!isHmFamily()) return;
        if (deviceType < 0 || deviceType > 255 || button < 0 || button > 255
                || action < 0 || action > 255 || fn < 0 || fn > 255) {
            return;
        }
        Task t = makeWrite(HeyMelodyProtocol.CMD_SET_GESTURE,
                HeyMelodyProtocol.setGesture(deviceType, button, action, fn),
                "设置耳机操控", HM_TIMEOUT_MS, new int[]{HeyMelodyProtocol.CMD_GESTURES});
        t.onAck = () -> {
            synchronized (lock) {
                for (HeyMelodyProtocol.GestureRecord g : hmGestures) {
                    if (g.deviceType == deviceType && g.button == button && g.action == action) {
                        g.fn = fn;
                    }
                }
            }
            notifyState();
        };
        tasks.offer(t);
    }

    void setPreset(int index) {
        if (!requireConnected()) return;
        if (isHmFamily()) {
            if (index < 0 || index > 255) return;
            synchronized (lock) {
                if (!hmEqPresets.isEmpty()) {
                    boolean found = false;
                    for (HeyMelodyProtocol.EqPreset p : hmEqPresets) {
                        if (p.id == index) {
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        toast("耳机未报告该音效预设");
                        return;
                    }
                }
            }
            Task hm = makeWrite(HeyMelodyProtocol.CMD_SET_EQ, HeyMelodyProtocol.setEq(index), "切换音效",
                    HM_TIMEOUT_MS, new int[]{HeyMelodyProtocol.CMD_EQ_CURRENT, HeyMelodyProtocol.CMD_EQ_ALL});
            hm.onAck = () -> {
                synchronized (lock) {
                    applyHmEqCurrentLocked(index);
                }
                notifyState();
            };
            tasks.offer(hm);
            return;
        }
        if (index < 0 || index > OneMoreProtocol.PRESET_CUSTOM) return;
        int[] readBacks = index == OneMoreProtocol.PRESET_CUSTOM
                ? new int[]{OneMoreProtocol.CMD_GET_PRESET_SOUND, OneMoreProtocol.CMD_GET_EQ_PARAMETERS}
                : new int[]{OneMoreProtocol.CMD_GET_PRESET_SOUND};
        Task t = makeWrite(OneMoreProtocol.CMD_SET_PRESET_SOUND, new byte[]{(byte) index},
                "切换风格音效", REPLY_TIMEOUT_MS, readBacks);
        t.onAck = () -> {
            synchronized (lock) {
                preset = index;
            }
            notifyState();
        };
        tasks.offer(t);
    }

    /** 下发自定义 EQ：先切到「自定义音效(0C)」，成功后再写 10 段参数。 */
    void applyCustomEq(String jsonArray) {
        if (!requireConnected()) return;
        if (isHmFamily()) {
            toast("当前耳机的自定义均衡器暂未适配");
            return;
        }
        int[] gains;
        try {
            JSONArray arr = new JSONArray(jsonArray);
            if (arr.length() != OneMoreProtocol.EQ_BANDS) {
                toast("EQ 参数数量不正确");
                return;
            }
            gains = new int[OneMoreProtocol.EQ_BANDS];
            for (int i = 0; i < gains.length; i++) {
                gains[i] = OneMoreProtocol.clamp(arr.getInt(i), OneMoreProtocol.EQ_UI_MIN, OneMoreProtocol.EQ_UI_MAX);
            }
        } catch (Exception e) {
            toast("EQ 参数格式错误");
            return;
        }
        boolean needPresetSwitch;
        synchronized (lock) {
            needPresetSwitch = preset != OneMoreProtocol.PRESET_CUSTOM;
        }
        final int[] targetGains = gains.clone();
        Task eqTask = makeWrite(OneMoreProtocol.CMD_SET_EQ_PARAMETERS,
                OneMoreProtocol.buildEqWritePayload(targetGains), "设置自定义音效", REPLY_TIMEOUT_MS,
                new int[]{OneMoreProtocol.CMD_GET_EQ_PARAMETERS, OneMoreProtocol.CMD_GET_PRESET_SOUND});
        eqTask.onAck = () -> {
            synchronized (lock) {
                preset = OneMoreProtocol.PRESET_CUSTOM;
                eq = targetGains.clone();
            }
            notifyState();
        };
        if (needPresetSwitch) {
            Task presetTask = makeWrite(OneMoreProtocol.CMD_SET_PRESET_SOUND,
                    new byte[]{(byte) OneMoreProtocol.PRESET_CUSTOM}, "切换自定义音效", REPLY_TIMEOUT_MS,
                    new int[]{OneMoreProtocol.CMD_GET_PRESET_SOUND});
            presetTask.onAck = () -> {
                synchronized (lock) {
                    preset = OneMoreProtocol.PRESET_CUSTOM;
                }
                notifyState();
                tasks.offer(eqTask);
            };
            tasks.offer(presetTask);
        } else {
            tasks.offer(eqTask);
        }
    }

    void clearLogs() {
        synchronized (lock) {
            logs.clear();
        }
        notifyState();
    }

    // =================== 状态快照与通知 ===================

    private void notifyState() {
        if (shutDown) return;
        if (!stateNotifyPending.compareAndSet(false, true)) return;
        mainHandler.post(() -> {
            stateNotifyPending.set(false);
            if (shutDown) return;
            listener.onState(buildStateJson());
        });
    }

    private void toast(String msg) {
        if (shutDown) return;
        log("! " + msg);
        mainHandler.post(() -> {
            if (!shutDown) listener.onToast(msg);
        });
    }

    private void log(String s) {
        if (shutDown) return;
        android.util.Log.i("SonoFlowS", s);
        String line = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date()) + " " + s;
        synchronized (lock) {
            logs.addLast(line);
            while (logs.size() > MAX_LOGS) logs.removeFirst();
        }
        // 日志变化不单独触发整页状态重绘；界面进入设置页时会主动拉取最新状态
    }

    void copyLogsToClipboard() {
        String text;
        synchronized (lock) {
            if (logs.isEmpty()) {
                toast("暂无日志可复制");
                return;
            }
            text = String.join("\n", logs);
        }
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) throw new IllegalStateException("no clipboard");
            cm.setPrimaryClip(ClipData.newPlainText("耳机控制调试日志", text));
            toast("日志已复制到剪贴板");
        } catch (Exception e) {
            toast("复制失败，请长按日志手动复制");
        }
    }

    String buildStateJson() {
        JSONObject o = new JSONObject();
        LinkedHashSet<String> activeAudio = activeAudioSnapshot();
        synchronized (lock) {
            try {
                o.put("connected", connected);
                o.put("connecting", connecting);
                o.put("userDisconnected", userDisconnected);
                o.put("deviceAddress", deviceAddress);
                o.put("deviceName", deviceName);
                boolean isHm = family == FAMILY_HEYMELODY;
                o.put("platform", isHm ? "heymelody" : "onemore");
                o.put("brand", isHm
                        ? (HeyMelodyProtocol.isRealme(hmProductId, deviceName) ? "realme" : "OPPO")
                        : "1MORE");
                o.put("model", isHm ? (hmModel.isEmpty() ? HeyMelodyProtocol.guessModel(deviceName) : hmModel)
                        : "SonoFlow S");
                o.put("ready", !isHm || hmReady);
                o.put("battery", battery);
                o.put("batteryLeft", isHm ? batteryLeft : -1);
                o.put("batteryRight", isHm ? batteryRight : -1);
                o.put("batteryCase", isHm ? batteryCase : -1);
                o.put("batteryLeftCharging", isHm && batteryLeftCharging);
                o.put("batteryRightCharging", isHm && batteryRightCharging);
                o.put("batteryCaseCharging", isHm && batteryCaseCharging);
                o.put("listenMode", listenMode);
                o.put("ancLevel", isHm ? ancLevel : -1);
                o.put("connectionMode", connectionMode);
                int gameVal;
                int hiResVal;
                if (isHm) {
                    int gid = gameFeatureIdLocked();
                    gameVal = gid >= 0 ? featureValueLocked(gid) : -1;
                    hiResVal = hasFeatureLocked(HeyMelodyProtocol.FEATURE_HIRES)
                            ? featureValueLocked(HeyMelodyProtocol.FEATURE_HIRES) : -1;
                } else {
                    gameVal = connectionMode < 0 ? -1 : (connectionMode == OneMoreProtocol.CONN_GAME ? 1 : 0);
                    hiResVal = connectionMode < 0 ? -1 : (connectionMode == OneMoreProtocol.CONN_LDAC ? 1 : 0);
                }
                o.put("gameMode", gameVal);
                o.put("hiRes", hiResVal);
                o.put("highQualityAudio", hiResVal);
                int spatialModeVal = isHm
                        ? (hmSpatialMode >= 0 ? hmSpatialMode : (spatial == 1 ? 1 : (spatial == 0 ? 0 : -1)))
                        : spatial;
                o.put("spatial", spatial);
                o.put("spatialMode", spatialModeVal);
                o.put("dual", dual);
                o.put("preset", preset);
                o.put("personalNoise", isHm && hasFeatureLocked(HeyMelodyProtocol.FEATURE_PERSONAL_NOISE)
                        ? featureValueLocked(HeyMelodyProtocol.FEATURE_PERSONAL_NOISE) : -1);
                o.put("wearDetection", isHm && hasFeatureLocked(HeyMelodyProtocol.FEATURE_WEAR_DETECTION)
                        ? featureValueLocked(HeyMelodyProtocol.FEATURE_WEAR_DETECTION) : -1);
                o.put("finding", isHm && finding);

                JSONArray eqPresetsArr = new JSONArray();
                if (isHm) {
                    for (HeyMelodyProtocol.EqPreset ep : hmEqPresets) {
                        JSONObject it = new JSONObject();
                        it.put("id", ep.id);
                        it.put("name", ep.name);
                        it.put("selected", ep.selected);
                        eqPresetsArr.put(it);
                    }
                }
                o.put("eqPresets", eqPresetsArr);

                JSONArray peersArr = new JSONArray();
                if (isHm) {
                    for (HeyMelodyProtocol.Peer peer : hmPeers) {
                        JSONObject it = new JSONObject();
                        it.put("name", peer.name);
                        it.put("connected", peer.connected);
                        it.put("thisDevice", peer.thisDevice);
                        it.put("audioActive", peer.audioActive);
                        peersArr.put(it);
                    }
                }
                o.put("peers", peersArr);

                JSONArray gesturesArr = new JSONArray();
                if (isHm && !hmGestures.isEmpty()) {
                    List<HeyMelodyProtocol.GestureRecord> snapshot = new ArrayList<>(hmGestures);
                    for (HeyMelodyProtocol.GestureRecord g : snapshot) {
                        JSONObject it = new JSONObject();
                        it.put("deviceType", g.deviceType);
                        it.put("button", g.button);
                        it.put("action", g.action);
                        it.put("fn", g.fn);
                        it.put("sideLabel", DeviceProfile.gestureSideLabel(g.deviceType));
                        it.put("actionLabel", DeviceProfile.gestureActionLabel(g.button, g.action));
                        it.put("fnLabel", DeviceProfile.gestureLabelForRecord(hmProductId, deviceName, g, snapshot));
                        JSONArray choicesArr = new JSONArray();
                        for (DeviceProfile.GestureChoice c : DeviceProfile.gestureChoicesForRecord(hmProductId, deviceName, g, snapshot)) {
                            JSONObject cj = new JSONObject();
                            cj.put("fn", c.fn);
                            cj.put("label", c.label);
                            choicesArr.put(cj);
                        }
                        it.put("choices", choicesArr);
                        gesturesArr.put(it);
                    }
                }
                o.put("gestures", gesturesArr);

                DeviceProfile.Features fp;
                if (isHm) {
                    boolean spatialSupported = hmSpatialMode >= 0
                            || hasFeatureLocked(HeyMelodyProtocol.FEATURE_SPATIAL_LEGACY);
                    boolean spatialModes = hmSpatialMode >= 0;
                    boolean gameSupported = gameFeatureIdLocked() >= 0;
                    boolean dualSupported = hasFeatureLocked(HeyMelodyProtocol.FEATURE_DUAL);
                    boolean gesturesSupported = DeviceProfile.supportsGestures(hmProductId, deviceName)
                            || !hmGestures.isEmpty();
                    boolean personalNoiseSupported = hasFeatureLocked(HeyMelodyProtocol.FEATURE_PERSONAL_NOISE);
                    boolean wearSupported = hasFeatureLocked(HeyMelodyProtocol.FEATURE_WEAR_DETECTION);
                    fp = DeviceProfile.heymelody(hmProductId, deviceName, spatialSupported, spatialModes,
                            hasFeatureLocked(HeyMelodyProtocol.FEATURE_HIRES), gameSupported,
                            dualSupported, gesturesSupported, personalNoiseSupported, wearSupported);
                } else {
                    fp = DeviceProfile.onemore();
                }
                o.put("features", featuresToJson(fp));
                o.put("heroImage", fp.heroImage);

                if (eq != null) {
                    JSONArray eqArr = new JSONArray();
                    for (int v : eq) eqArr.put(v);
                    o.put("eq", eqArr);
                } else {
                    o.put("eq", JSONObject.NULL);
                }
                o.put("firmware", firmware);
                o.put("lastError", lastError);
                o.put("stage", connectStage);
                o.put("scanning", scanning);

                JSONArray scanArr = new JSONArray();
                for (Map.Entry<String, String> e : scanFound.entrySet()) {
                    JSONObject it = new JSONObject();
                    it.put("address", e.getKey());
                    it.put("name", e.getValue());
                    it.put("bonded", isBondedLocked(e.getKey()));
                    it.put("active", HeadsetSelector.containsIgnoreCase(activeAudio, e.getKey()));
                    scanArr.put(it);
                }
                o.put("scanResults", scanArr);

                JSONArray bondedArr = new JSONArray();
                for (Map.Entry<String, String> e : bondedMap.entrySet()) {
                    JSONObject it = new JSONObject();
                    it.put("address", e.getKey());
                    it.put("name", e.getValue());
                    it.put("active", HeadsetSelector.containsIgnoreCase(activeAudio, e.getKey()));
                    bondedArr.put(it);
                }
                o.put("bonded", bondedArr);

                JSONArray logArr = new JSONArray();
                for (Iterator<String> it = logs.iterator(); it.hasNext(); ) logArr.put(it.next());
                o.put("logs", logArr);
            } catch (JSONException ignored) {
            }
        }
        boolean btEnabled = false;
        boolean btSupported = adapter != null;
        try {
            if (adapter != null && hasConnectPermission()) btEnabled = adapter.isEnabled();
        } catch (Exception ignored) {
        }
        try {
            o.put("btEnabled", btEnabled);
            o.put("btSupported", btSupported);
        } catch (JSONException ignored) {
        }
        return o.toString();
    }

    private static JSONObject featuresToJson(DeviceProfile.Features f) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("battery", new JSONObject().put("style", f.batteryComponents ? "components" : "single"));
        o.put("anc", new JSONObject().put("levels", f.ancLevels));
        o.put("spatial", new JSONObject().put("supported", f.spatialSupported).put("modes", f.spatialModes));
        o.put("audioQuality", new JSONObject()
                .put("supported", f.highQualitySupported)
                .put("type", f.highQualityType == null ? "" : f.highQualityType)
                .put("label", f.highQualityLabel == null ? "" : f.highQualityLabel)
                .put("conflictsWithSpatial", f.highQualityConflictsWithSpatial));
        o.put("gameMode", f.gameMode);
        o.put("equalizer", new JSONObject()
                .put("presets", f.eqPresets)
                .put("style", f.eqStyle)
                .put("label", f.eqLabel)
                .put("custom", f.customEq));
        o.put("dualDevice", new JSONObject().put("supported", f.dualSupported).put("peers", f.dualPeers));
        o.put("gestures", f.gestures);
        o.put("findEarbuds", f.findEarbuds);
        o.put("personalNoise", f.personalNoise);
        o.put("wearDetection", f.wearDetection);
        o.put("guide", f.guide);
        return o;
    }

    private boolean isBondedLocked(String address) {
        return bondedMap.containsKey(address);
    }

    private boolean requireConnected() {
        if (adapter == null) {
            toast("此设备不支持蓝牙");
            return false;
        }
        if (!hasConnectPermission()) {
            toast("缺少蓝牙权限，请先授权");
            return false;
        }
        if (!connected) {
            toast("耳机未连接，请先连接耳机");
            return false;
        }
        return true;
    }

    // =================== 任务与队列 ===================

    private static final class Task {
        int cmd;
        byte[] payload;
        int timeoutMs;
        long delayMs;
        String label;
        boolean write;
        boolean silent;
        boolean connectTask;
        boolean readyTask;
        String connectAddress;
        int generation;
        int[] readBacks;
        Runnable onAck;
        Runnable onFail;
        String coalesceKey;

        static Task connect(String address, int gen) {
            Task t = new Task();
            t.connectTask = true;
            t.connectAddress = address;
            t.generation = gen;
            return t;
        }

        static Task ready() {
            Task t = new Task();
            t.readyTask = true;
            return t;
        }
    }

    private Task makeRead(int cmd) {
        Task t = new Task();
        t.cmd = cmd;
        boolean hm;
        synchronized (lock) {
            hm = family == FAMILY_HEYMELODY;
        }
        if (hm) {
            if (cmd == HeyMelodyProtocol.CMD_ANC) t.payload = HeyMelodyProtocol.queryAnc();
            else if (cmd == HeyMelodyProtocol.CMD_FEATURES) t.payload = HeyMelodyProtocol.queryFeatures();
            else t.payload = HeyMelodyProtocol.empty();
            t.timeoutMs = HM_TIMEOUT_MS;
        } else {
            t.payload = cmd == OneMoreProtocol.CMD_GET_EQ_PARAMETERS
                    ? OneMoreProtocol.buildEqReadPayload() : OneMoreProtocol.EMPTY;
            t.timeoutMs = REPLY_TIMEOUT_MS;
        }
        t.write = false;
        return t;
    }

    /** 需要自定义查询负载的读取任务（如 0x0108 触摸表回退负载）。 */
    private Task makeReadWithPayload(int cmd, byte[] payload, int timeoutMs) {
        Task t = new Task();
        t.cmd = cmd;
        t.payload = payload;
        t.timeoutMs = timeoutMs;
        t.write = false;
        return t;
    }

    private Task makeWrite(int cmd, byte[] payload, String label, int timeoutMs, int[] readBacks) {
        Task t = new Task();
        t.cmd = cmd;
        t.payload = payload;
        t.timeoutMs = timeoutMs;
        t.label = label;
        t.write = true;
        t.readBacks = readBacks;
        return t;
    }

    private void offerReads(int[] cmds) {
        if (cmds == null || !connected) return;
        boolean first = true;
        for (int c : cmds) {
            Task t = makeRead(c);
            if (first) {
                t.delayMs = READBACK_DELAY_MS;
                first = false;
            }
            tasks.offer(t);
        }
    }

    /** 连续切换降噪时只保留最新一条待发指令，并丢弃排队中的旧 ANC 回读，避免逐个等 RTT。 */
    private void enqueueListenTask(Task t, boolean hm) {
        final int readCmd = hm ? HeyMelodyProtocol.CMD_ANC : OneMoreProtocol.CMD_GET_LISTEN_MODE;
        tasks.removeIf(x -> "anc".equals(x.coalesceKey)
                || (!x.write && !x.connectTask && !x.readyTask && x.cmd == readCmd));
        // 插到队头，避免排在连接初始化的一长串读取或普通开关任务后面
        tasks.offerFirst(t);
        ancPrioritySeq++;
    }

    private void workerLoop() {
        while (workerRunning) {
            Task t;
            try {
                t = tasks.poll(400, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            drainIncoming();
            if (t == null) continue;
            if (t.delayMs > 0) {
                final int seqAtDelay = ancPrioritySeq;
                final long delayEnd = SystemClock.elapsedRealtime() + t.delayMs;
                boolean preempted = false;
                boolean interrupted = false;
                while (true) {
                    long remain = delayEnd - SystemClock.elapsedRealtime();
                    if (remain <= 0) break;
                    if (ancPrioritySeq != seqAtDelay) {
                        preempted = true;
                        break;
                    }
                    try {
                        Thread.sleep(Math.min(20L, remain));
                    } catch (InterruptedException e) {
                        interrupted = true;
                        break;
                    }
                }
                if (interrupted) break;
                if (preempted) {
                    // 有新的降噪切换进来：延迟回读放回队尾，先执行 ANC 写任务
                    t.delayMs = 0;
                    tasks.offerLast(t);
                    continue;
                }
            }
            if (t.connectTask) {
                doConnect(t);
                continue;
            }
            if (t.readyTask) {
                synchronized (lock) {
                    hmReady = true;
                    recomputeHmDerivedLocked();
                }
                notifyState();
                continue;
            }
            runTask(t);
            try {
                Thread.sleep(WRITE_GAP_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void drainIncoming() {
        OneMoreProtocol.Frame f;
        while ((f = incoming.poll()) != null) {
            if (isHmFamily()) handleHmUnsolicited(f);
            else handleUnsolicited(f);
        }
    }

    private void runTask(Task t) {
        if (isHmFamily()) {
            runHmTask(t);
            return;
        }
        BluetoothSocket s = socket;
        OutputStream o = out;
        final int myGen;
        synchronized (lock) {
            myGen = generation;
        }
        if (!connected || s == null || o == null) {
            if (t.onFail != null) t.onFail.run();
            if (t.write && !t.silent) {
                toast(t.label + "失败：耳机未连接");
                offerReads(t.readBacks);
            }
            return;
        }
        // 队列级互斥兜底：前一条开关已 ack 提交后，后一条互斥指令在真正发送前再校验一次
        if (t.write && t.cmd == OneMoreProtocol.CMD_SET_CONNECTION_MODE && t.payload.length > 0
                && (t.payload[0] & 0xFF) == OneMoreProtocol.CONN_LDAC) {
            boolean blocked;
            synchronized (lock) {
                blocked = spatial == 1;
            }
            if (blocked) {
                if (t.onFail != null) t.onFail.run();
                if (!t.silent) toast("请先关闭空间音效，空间音效与 LDAC 不可同时开启");
                offerReads(t.readBacks);
                return;
            }
        }
        if (t.write && t.cmd == OneMoreProtocol.CMD_SET_SPATIAL_AUDIO && t.payload.length > 0
                && (t.payload[0] & 0xFF) == 1) {
            boolean blocked;
            synchronized (lock) {
                blocked = connectionMode == OneMoreProtocol.CONN_LDAC;
            }
            if (blocked) {
                if (t.onFail != null) t.onFail.run();
                if (!t.silent) toast("请先关闭 LDAC，空间音效与 LDAC 不可同时开启");
                offerReads(t.readBacks);
                return;
            }
        }
        int mySeq;
        synchronized (lock) {
            seq = (seq + 1) & 0xFFFF;
            mySeq = seq;
        }
        // 发送前丢弃队列里同命令的残留/迟到旧帧，避免被当成本次应答
        incoming.removeIf(f -> f.command == t.cmd);
        byte[] frame = OneMoreProtocol.encode(t.cmd, mySeq, t.payload);
        try {
            o.write(frame);
            o.flush();
            log("TX " + OneMoreProtocol.cmdName(t.cmd) + " " + OneMoreProtocol.hexHead(t.payload, 24)
                    + "  [" + OneMoreProtocol.hex(frame) + "]");
        } catch (IOException e) {
            log("TX 失败（" + OneMoreProtocol.cmdName(t.cmd) + "）: " + e.getMessage());
            if (t.onFail != null) t.onFail.run();
            handleIoLoss(s, e);
            if (t.write && !t.silent && generation == myGen && connected) {
                toast(t.label + "失败：连接已断开");
            }
            return;
        }

        long deadline = SystemClock.elapsedRealtime() + t.timeoutMs;
        byte[] reply = null;
        boolean got = false;
        while (true) {
            long remain = deadline - SystemClock.elapsedRealtime();
            if (remain <= 0) break;
            OneMoreProtocol.Frame f;
            try {
                f = incoming.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (f == null) break;
            if (f.command == t.cmd) {
                reply = f.payload;
                got = true;
                break;
            }
            handleUnsolicited(f);
        }

        if (!got) {
            if (myGen != generation || !connected) return; // 握手/连接状态已被用户操作或重连取代，静默丢弃
            log("RX 超时 " + OneMoreProtocol.cmdName(t.cmd));
            if (t.onFail != null) t.onFail.run();
            if (t.write && !t.silent) {
                toast(t.label + "失败：耳机无响应");
                offerReads(t.readBacks);
            }
            return;
        }
        log("RX " + OneMoreProtocol.cmdName(t.cmd) + " " + OneMoreProtocol.hexHead(reply, 24));

        if (t.write) {
            int r = reply.length > 0 ? (reply[0] & 0xFF) : -1;
            if (r == 1) {
                if (t.onAck != null) t.onAck.run();
                offerReads(t.readBacks);
            } else {
                if (t.onFail != null) t.onFail.run();
                if (r == 0) {
                    if (!t.silent) toast(t.label + "失败：耳机拒绝（返回 0）");
                } else if (r == 2) {
                    if (!t.silent) toast(t.label + "失败：需要两只耳机同时连接");
                } else {
                    log("  未知写应答 " + r);
                }
                offerReads(t.readBacks);
            }
        } else {
            handleRead(t.cmd, reply);
        }
    }

    // =================== HeyMelody 任务与状态处理 ===================

    private void runHmTask(Task t) {
        BluetoothSocket s = socket;
        OutputStream o = out;
        final int myGen;
        synchronized (lock) {
            myGen = generation;
        }
        if (!connected || s == null || o == null) {
            if (t.onFail != null) t.onFail.run();
            if (t.write && !t.silent) {
                toast(t.label + "失败：耳机未连接");
                offerReads(t.readBacks);
            }
            return;
        }
        int mySeq;
        synchronized (lock) {
            hmSeq = (hmSeq + 1) & 0xFF;
            if (hmSeq == 0) hmSeq = 1;
            mySeq = hmSeq;
        }
        int expected = HeyMelodyProtocol.replyCmd(t.cmd);
        incoming.removeIf(f -> f.command == expected);
        byte[] frame = HeyMelodyProtocol.encode(t.cmd, mySeq, t.payload);
        try {
            o.write(frame);
            o.flush();
            log("TX " + HeyMelodyProtocol.cmdName(t.cmd) + " " + HeyMelodyProtocol.hexHead(t.payload, 24)
                    + "  [" + HeyMelodyProtocol.hex(frame) + "]");
        } catch (IOException e) {
            log("TX 失败（" + HeyMelodyProtocol.cmdName(t.cmd) + "）: " + e.getMessage());
            if (t.onFail != null) t.onFail.run();
            handleIoLoss(s, e);
            if (t.write && !t.silent && generation == myGen && connected) {
                toast(t.label + "失败：连接已断开");
            }
            return;
        }

        long deadline = SystemClock.elapsedRealtime() + t.timeoutMs;
        byte[] reply = null;
        boolean got = false;
        while (true) {
            long remain = deadline - SystemClock.elapsedRealtime();
            if (remain <= 0) break;
            OneMoreProtocol.Frame f;
            try {
                f = incoming.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (f == null) break;
            if (f.command == expected) {
                reply = f.payload;
                got = true;
                break;
            }
            handleHmUnsolicited(f);
        }

        if (!got) {
            if (myGen != generation || !connected) return;
            log("RX 超时 " + HeyMelodyProtocol.cmdName(t.cmd));
            if (t.write) {
                if (t.onFail != null) t.onFail.run();
                if (!t.silent) {
                    toast(t.label + "失败：耳机无响应");
                    offerReads(t.readBacks);
                }
            } else {
                handleHmReadUnavailable(t.cmd);
            }
            return;
        }
        log("RX " + HeyMelodyProtocol.cmdName(t.cmd) + " " + HeyMelodyProtocol.hexHead(reply, 24));

        if (t.write) {
            int st = HeyMelodyProtocol.status(reply);
            if (st == 0) {
                if (t.onAck != null) t.onAck.run();
                offerReads(t.readBacks);
            } else {
                if (t.onFail != null) t.onFail.run();
                if (!t.silent) {
                    String extra = st >= 0 ? String.format(Locale.US, "（0x%02X）", st) : "";
                    toast(t.label + "失败：耳机拒绝" + extra);
                }
                offerReads(t.readBacks);
            }
        } else {
            handleHmRead(t.cmd, reply);
        }
    }

    private void handleHmRead(int cmd, byte[] payload) {
        int st = HeyMelodyProtocol.status(payload);
        if (st != 0) {
            log("HM " + HeyMelodyProtocol.cmdName(cmd) + " 返回状态 " + st);
            handleHmReadUnavailable(cmd);
            return;
        }
        boolean notify = false;
        switch (cmd) {
            case HeyMelodyProtocol.CMD_CAPABILITY:
                log("HM 能力位图 " + HeyMelodyProtocol.hexHead(
                        payload.length > 1 ? java.util.Arrays.copyOfRange(payload, 1, payload.length) : payload, 24));
                break;
            case HeyMelodyProtocol.CMD_PRODUCT_ID: {
                String pid = HeyMelodyProtocol.decodeProductId(payload);
                if (pid != null) {
                    synchronized (lock) {
                        hmProductId = pid;
                        hmModel = HeyMelodyProtocol.modelName(pid);
                        prefs.edit().putString(protoPrefKey(deviceAddress), "heymelody").apply();
                    }
                    log("HM 型号 " + pid + " → " + HeyMelodyProtocol.modelName(pid));
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_VERSION: {
                HeyMelodyProtocol.VersionInfo info = HeyMelodyProtocol.decodeVersion(payload);
                if (info != null && !info.earVersion.isEmpty()) {
                    synchronized (lock) {
                        firmware = info.earVersion;
                    }
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_BATTERY: {
                HeyMelodyProtocol.Battery b = HeyMelodyProtocol.decodeBattery(payload);
                if (b != null) {
                    synchronized (lock) {
                        applyHmBatteryLocked(b);
                    }
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_ANC: {
                synchronized (lock) {
                    int idx = HeyMelodyProtocol.decodeAncIndex(payload, hmAncLayoutLocked());
                    // 乐观切换尚未被耳机确认时，忽略可能属于旧状态的读回
                    if (idx >= 0 && !listenSyncPending) {
                        int oldMode = listenMode;
                        int oldLevel = ancLevel;
                        applyHmAncIndexLocked(idx);
                        notify = oldMode != listenMode || oldLevel != ancLevel;
                    }
                }
                break;
            }
            case HeyMelodyProtocol.CMD_FEATURES: {
                java.util.Map<Integer, Integer> map = HeyMelodyProtocol.decodeFeatures(payload);
                if (map != null) {
                    synchronized (lock) {
                        hmFeatures.clear();
                        hmFeatures.putAll(map);
                        recomputeHmDerivedLocked();
                    }
                    log("HM 功能开关 " + map);
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_EQ_CURRENT: {
                Integer id = HeyMelodyProtocol.decodeEqCurrent(payload);
                if (id != null) {
                    synchronized (lock) {
                        applyHmEqCurrentLocked(id);
                    }
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_EQ_ALL: {
                java.util.List<HeyMelodyProtocol.EqPreset> list = HeyMelodyProtocol.decodeEqPresets(payload);
                if (list != null && !list.isEmpty()) {
                    synchronized (lock) {
                        applyHmEqListLocked(list);
                    }
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_GESTURES: {
                java.util.List<HeyMelodyProtocol.GestureRecord> list = HeyMelodyProtocol.decodeGestures(payload);
                if (list != null) {
                    synchronized (lock) {
                        hmGestures.clear();
                        hmGestures.addAll(list);
                        hmGestureRetryUsed = false;
                    }
                    log("HM 耳机操控 " + list.size() + " 项");
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_SPATIAL: {
                int mode = HeyMelodyProtocol.decodeSpatialMode(payload);
                synchronized (lock) {
                    if (mode >= 0) hmSpatialMode = mode;
                    recomputeHmDerivedLocked();
                }
                notify = true;
                break;
            }
            case HeyMelodyProtocol.CMD_PEERS: {
                java.util.List<HeyMelodyProtocol.Peer> peers = HeyMelodyProtocol.decodePeers(payload);
                if (peers != null) {
                    synchronized (lock) {
                        hmPeers.clear();
                        hmPeers.addAll(peers);
                    }
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_NOTIFY_SUPPORT: {
                int[] ids = HeyMelodyProtocol.decodeNotifySupport(payload);
                if (ids == null) ids = new int[]{1, 2, 3};
                synchronized (lock) {
                    hmNotifyInitialized = true;
                }
                Task reg = makeWrite(HeyMelodyProtocol.CMD_REGISTER_NOTIFY, HeyMelodyProtocol.registerNotify(ids),
                        "注册通知", HM_TIMEOUT_MS, null);
                reg.silent = true;
                tasks.offer(reg);
                break;
            }
            default:
                break;
        }
        if (notify) notifyState();
    }

    private void applyHmEqListLocked(java.util.List<HeyMelodyProtocol.EqPreset> list) {
        hmEqPresets.clear();
        hmEqPresets.addAll(list);
        int selected = -1;
        for (HeyMelodyProtocol.EqPreset p : hmEqPresets) {
            if (p.selected) {
                selected = p.id;
                break;
            }
        }
        // 列表自带 selected 时以设备上报为准，避免被另一台手机改过的旧本地值覆盖
        if (selected >= 0) {
            preset = selected;
        } else if (preset >= 0) {
            boolean found = false;
            for (HeyMelodyProtocol.EqPreset p : hmEqPresets) {
                if (p.id == preset) {
                    p.selected = true;
                    found = true;
                    break;
                }
            }
            if (!found) preset = -1;
        }
    }

    private void handleHmReadUnavailable(int cmd) {
        boolean notify = false;
        if (cmd == HeyMelodyProtocol.CMD_GESTURES) {
            boolean retry;
            synchronized (lock) {
                retry = !hmGestureRetryUsed;
                if (retry) hmGestureRetryUsed = true;
            }
            if (retry) {
                Task t = makeReadWithPayload(HeyMelodyProtocol.CMD_GESTURES,
                        new byte[]{0x02, 0x03, 0x01}, HM_TIMEOUT_MS);
                t.delayMs = READBACK_DELAY_MS;
                tasks.offer(t);
            }
        } else if (cmd == HeyMelodyProtocol.CMD_FEATURES) {
            synchronized (lock) {
                recomputeHmDerivedLocked();
            }
            notify = true;
        } else if (cmd == HeyMelodyProtocol.CMD_NOTIFY_SUPPORT) {
            boolean already;
            synchronized (lock) {
                already = hmNotifyInitialized;
                hmNotifyInitialized = true;
            }
            if (!already) {
                Task reg = makeWrite(HeyMelodyProtocol.CMD_REGISTER_NOTIFY,
                        new byte[]{3, 1, 2, 3}, "注册通知", HM_TIMEOUT_MS, null);
                reg.silent = true;
                tasks.offer(reg);
            }
        }
        if (notify) notifyState();
    }

    private void handleHmUnsolicited(OneMoreProtocol.Frame f) {
        log("RX* " + HeyMelodyProtocol.cmdName(f.command) + " " + HeyMelodyProtocol.hexHead(f.payload, 32));
        boolean notify = false;
        switch (f.command) {
            case HeyMelodyProtocol.CMD_PUSH: {
                if (f.payload == null || f.payload.length < 1) break;
                int event = f.payload[0] & 0xFF;
                if (event == 0x01) {
                    HeyMelodyProtocol.Battery b = HeyMelodyProtocol.decodeBatteryPush(f.payload);
                    if (b != null) {
                        synchronized (lock) {
                            applyHmBatteryLocked(b);
                        }
                        notify = true;
                    }
                } else if (event == 0x03) {
                    boolean smartLevelPush = HeyMelodyProtocol.isSmartLevelPush(f.payload);
                    synchronized (lock) {
                        if (!listenSyncPending) {
                            if (smartLevelPush && listenMode == 1 && ancLevel == HeyMelodyProtocol.ANC_SMART) {
                                // 用户仍处于“智能动态”：忽略耳机上报的实时子档，避免界面跳到固定档
                            } else {
                                int idx = HeyMelodyProtocol.decodeAncPush(f.payload, hmAncLayoutLocked());
                                if (idx >= 0) {
                                    int oldMode = listenMode;
                                    int oldLevel = ancLevel;
                                    applyHmAncIndexLocked(idx);
                                    notify = oldMode != listenMode || oldLevel != ancLevel;
                                }
                            }
                        }
                    }
                } else if (event == 0x06) {
                    java.util.List<HeyMelodyProtocol.Peer> peers = HeyMelodyProtocol.decodePeerPush(f.payload);
                    if (peers != null) {
                        synchronized (lock) {
                            hmPeers.clear();
                            hmPeers.addAll(peers);
                        }
                        notify = true;
                    }
                }
                break;
            }
            case HeyMelodyProtocol.CMD_PUSH_FEATURE: {
                if (f.payload != null && f.payload.length >= 3 && f.payload[0] == 0x01) {
                    int id = f.payload[1] & 0xFF;
                    int val = f.payload[2] & 0xFF;
                    if (id == HeyMelodyProtocol.FEATURE_GAME_MAIN || id == HeyMelodyProtocol.FEATURE_GAME_LEGACY
                            || id == HeyMelodyProtocol.FEATURE_DUAL || id == HeyMelodyProtocol.FEATURE_HIRES
                            || id == HeyMelodyProtocol.FEATURE_SPATIAL_LEGACY
                            || id == HeyMelodyProtocol.FEATURE_WEAR_DETECTION
                            || id == HeyMelodyProtocol.FEATURE_PERSONAL_NOISE) {
                        synchronized (lock) {
                            hmFeatures.put(id, val);
                            recomputeHmDerivedLocked();
                        }
                        notify = true;
                    }
                }
                break;
            }
            case HeyMelodyProtocol.CMD_PUSH_EQ_CURRENT: {
                int id = HeyMelodyProtocol.decodeEqCurrentPush(f.payload);
                if (id >= 0) {
                    synchronized (lock) {
                        applyHmEqCurrentLocked(id);
                    }
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_PUSH_EQ_LIST: {
                java.util.List<HeyMelodyProtocol.EqPreset> list = HeyMelodyProtocol.decodeEqList(f.payload);
                if (list != null && !list.isEmpty()) {
                    synchronized (lock) {
                        applyHmEqListLocked(list);
                    }
                    notify = true;
                }
                break;
            }
            case HeyMelodyProtocol.CMD_PUSH_SPATIAL: {
                if (f.payload != null && f.payload.length >= 1) {
                    int mode = (f.payload.length >= 2 && f.payload[0] == 0)
                            ? (f.payload[1] & 0xFF) : (f.payload[0] & 0xFF);
                    if (mode <= 2) {
                        synchronized (lock) {
                            hmSpatialMode = mode;
                            recomputeHmDerivedLocked();
                        }
                        notify = true;
                    }
                }
                break;
            }
            default:
                break;
        }
        if (notify) notifyState();
    }

    private void handleUnsolicited(OneMoreProtocol.Frame f) {
        log("RX* " + OneMoreProtocol.cmdName(f.command) + " " + OneMoreProtocol.hexHead(f.payload, 24));
        switch (f.command) {
            case OneMoreProtocol.CMD_GET_BINAURAL_INFO:
            case OneMoreProtocol.CMD_GET_LISTEN_MODE:
            case OneMoreProtocol.CMD_GET_CONNECTION_MODE:
            case OneMoreProtocol.CMD_GET_DUAL_DEVICE:
            case OneMoreProtocol.CMD_GET_SPATIAL_AUDIO:
            case OneMoreProtocol.CMD_GET_PRESET_SOUND:
            case OneMoreProtocol.CMD_GET_EQ_PARAMETERS:
                handleRead(f.command, f.payload);
                break;
            default:
                break;
        }
    }

    private void handleRead(int cmd, byte[] p) {
        boolean changed = true;
        synchronized (lock) {
            switch (cmd) {
                case OneMoreProtocol.CMD_GET_BINAURAL_INFO: {
                    if (p.length < 10) {
                        changed = false;
                        break;
                    }
                    // 与官方 App 一致：电量按最接近的 10 取整（DispatcherKt.roundUpToNearestTen）
                    int leftRaw = p[4] & 0xFF;
                    int rightRaw = p[8] & 0xFF;
                    int level = -1;
                    if (leftRaw >= 1 && leftRaw <= 100) level = Math.min(100, ((leftRaw + 5) / 10) * 10);
                    else if (rightRaw >= 1 && rightRaw <= 100) level = Math.min(100, ((rightRaw + 5) / 10) * 10);
                    battery = level;
                    int[] ver;
                    if (leftRaw != 0) {
                        ver = new int[]{p[1] & 0xFF, p[2] & 0xFF, p[3] & 0xFF};
                    } else {
                        ver = new int[]{p[5] & 0xFF, p[6] & 0xFF, p[7] & 0xFF};
                    }
                    firmware = Integer.toHexString(ver[0]) + "." + Integer.toHexString(ver[1]) + "." + Integer.toHexString(ver[2]);
                    break;
                }
                case OneMoreProtocol.CMD_GET_LISTEN_MODE:
                    if (listenSyncPending) {
                        changed = false;
                    } else if (p.length >= 1) {
                        listenMode = p[0] & 0xFF;
                        confirmedListenMode = listenMode;
                        confirmedAncLevel = -1;
                    } else {
                        changed = false;
                    }
                    break;
                case OneMoreProtocol.CMD_GET_CONNECTION_MODE:
                    if (p.length >= 1) connectionMode = p[0] & 0xFF;
                    else changed = false;
                    break;
                case OneMoreProtocol.CMD_GET_SPATIAL_AUDIO:
                    if (p.length >= 1) spatial = (p[0] & 0xFF) == 1 ? 1 : 0;
                    else changed = false;
                    break;
                case OneMoreProtocol.CMD_GET_DUAL_DEVICE:
                    if (p.length >= 1) dual = (p[0] & 0xFF) == 1 ? 1 : 0;
                    else changed = false;
                    break;
                case OneMoreProtocol.CMD_GET_PRESET_SOUND:
                    if (p.length >= 1) preset = p[0] & 0xFF;
                    else changed = false;
                    break;
                case OneMoreProtocol.CMD_GET_EQ_PARAMETERS: {
                    int[] parsed = OneMoreProtocol.parseEqRead(p);
                    if (parsed != null) eq = parsed;
                    else changed = false;
                    break;
                }
                default:
                    changed = false;
                    break;
            }
            if (changed && p != null && p.length > 0) {
                // 收到合法的 1MORE 帧应答才确认该设备确实走 1MORE 协议，避免把仅能建 SPP 的设备当成耳机
                prefs.edit().putString(protoPrefKey(deviceAddress), "onemore").apply();
            }
        }
        if (changed) notifyState();
    }

    // =================== 连接实现 ===================

    @SuppressLint("MissingPermission")
    private void doConnect(Task t) {
        final int myGen = t.generation;
        final String address = t.connectAddress;
        if (adapter == null) return;
        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(address);
        } catch (Exception e) {
            failConnect(myGen, "设备地址无效");
            return;
        }
        try {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (Exception ignored) {
        }

        BluetoothSocket s = null;
        IOException last = null;
        final boolean hm = isHmFamily();
        // 1MORE：直连通道 1 → 标准 SPP secure → insecure。
        // OPPO / realme（HeyMelody）：官方使用服务 UUID 0000079A… 走 SDP 建连；失败时回退到 X 系列实测通道 15 和标准 SPP。
        final String[] stageNames;
        final int maxAttempts;
        final long attemptTimeoutMs;
        if (hm) {
            stageNames = new String[]{
                    "正在连接耳机控制通道（1/4）",
                    "正在尝试备用 RFCOMM 通道 15（2/4）",
                    "正在尝试标准 SPP（3/4）",
                    "正在尝试备用 SPP（4/4）"
            };
            maxAttempts = 4;
            attemptTimeoutMs = 5000;
        } else {
            stageNames = new String[]{"正在尝试通道 1/3：直连 RFCOMM 通道 1", "正在尝试通道 2/3：标准 SPP", "正在尝试通道 3/3：备用 SPP"};
            maxAttempts = 3;
            attemptTimeoutMs = 6000;
        }
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            synchronized (lock) {
                if (myGen != generation) return;
                connectStage = stageNames[attempt - 1] + "…";
            }
            log(stageNames[attempt - 1] + "…");
            notifyState();
            final BluetoothSocket sock;
            try {
                if (hm) {
                    if (attempt == 1) {
                        s = dev.createRfcommSocketToServiceRecord(HEYMELODY_UUID);
                    } else if (attempt == 2) {
                        Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                        s = (BluetoothSocket) m.invoke(dev, 15);
                    } else if (attempt == 3) {
                        s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                    } else {
                        s = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                    }
                } else if (attempt == 1) {
                    Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                    s = (BluetoothSocket) m.invoke(dev, 1);
                } else if (attempt == 2) {
                    s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                } else {
                    s = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                }
                sock = s;
            } catch (Exception e) {
                last = new IOException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                log("连接尝试" + attempt + " 创建 socket 失败: " + last.getMessage());
                continue;
            }
            if (sock == null) continue;
            connectingSocket = sock;
            log("通道 " + attempt + " 已创建 socket，等待手机蓝牙栈完成连接…");

            // 把阻塞的 connect() 放到独立守护线程里限时等待：
            // 即使某些机型上 close() 无法打断底层 connect，也保证主流程按时放弃该通道、继续尝试下一种方式
            final AtomicReference<IOException> errRef = new AtomicReference<>();
            final CountDownLatch latch = new CountDownLatch(1);
            Thread ct = new Thread(() -> {
                try {
                    sock.connect();
                } catch (SecurityException se) {
                    errRef.set(new IOException("缺少蓝牙权限"));
                } catch (IOException e) {
                    errRef.set(e);
                } catch (Exception e) {
                    errRef.set(new IOException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                } finally {
                    latch.countDown();
                }
            }, "sono-connect-" + attempt);
            ct.setDaemon(true);
            ct.start();
            boolean finished;
            try {
                finished = latch.await(attemptTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                closeQuietly(sock);
                return;
            }
            if (finished && errRef.get() == null) {
                connectingSocket = null;
                log("socket 连接成功（尝试 " + attempt + "）");
                break;
            }
            if (!finished) {
                last = new IOException("连接超时");
                log("通道 " + attempt + " " + (attemptTimeoutMs / 1000) + " 秒内未完成连接，放弃该通道并尝试下一种方式");
            } else {
                last = errRef.get() != null ? errRef.get() : new IOException("未知错误");
                log("连接尝试" + attempt + " 失败: " + last.getMessage());
            }
            closeQuietly(sock);
            s = null;
            connectingSocket = null;
            if (last != null && "缺少蓝牙权限".equals(last.getMessage())) break;
            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(CONNECT_RETRY_GAP_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        synchronized (lock) {
            if (myGen != generation) {
                closeQuietly(s);
                return;
            }
        }
        if (s == null) {
            failConnect(myGen, "连接失败：" + (last != null && last.getMessage() != null ? last.getMessage() : "未知错误"));
            return;
        }

        OutputStream o;
        try {
            o = s.getOutputStream();
        } catch (IOException e) {
            closeQuietly(s);
            failConnect(myGen, "连接失败：无法打开数据通道");
            return;
        }
        synchronized (lock) {
            if (myGen != generation) {
                closeQuietly(s);
                return;
            }
            socket = s;
            out = o;
            connected = true;
            connecting = false;
            lastError = "";
            connectStage = "";
            connectedAtMs = SystemClock.elapsedRealtime();
            seq = 0;
            lastAutoFailAtMs = 0;
            lastAutoFailAddress = "";
            // 仅成功连接后更新上次设备，避免误点其他设备导致下次启动反复自动连接失败
            prefs.edit().putString(KEY_LAST_ADDRESS, address).apply();
        }
        log("已连接 " + deviceName + " (" + address + ")");
        startReader(s, myGen, hm);
        notifyState();

        if (hm) {
            Task vendor = makeWrite(HeyMelodyProtocol.CMD_VENDOR_ID, HeyMelodyProtocol.vendorId(),
                    "发送厂商ID", HM_TIMEOUT_MS, null);
            vendor.silent = true;
            tasks.offer(vendor);
            offerReads(new int[]{
                    HeyMelodyProtocol.CMD_CAPABILITY,
                    HeyMelodyProtocol.CMD_PRODUCT_ID,
                    HeyMelodyProtocol.CMD_VERSION,
                    HeyMelodyProtocol.CMD_NOTIFY_SUPPORT,
                    HeyMelodyProtocol.CMD_BATTERY,
                    HeyMelodyProtocol.CMD_ANC,
                    HeyMelodyProtocol.CMD_FEATURES,
                    HeyMelodyProtocol.CMD_SPATIAL,
                    HeyMelodyProtocol.CMD_EQ_CURRENT,
                    HeyMelodyProtocol.CMD_EQ_ALL,
                    HeyMelodyProtocol.CMD_PEERS,
                    HeyMelodyProtocol.CMD_GESTURES
            });
            tasks.offer(Task.ready());
        } else {
            // 首帧握手 004D 01（官方 App 首帧；即使无应答也继续读状态）
            Task hs = makeWrite(OneMoreProtocol.CMD_HANDSHAKE, new byte[]{0x01}, "握手", 800, null);
            hs.silent = true;
            tasks.offer(hs);
            offerReads(new int[]{
                    OneMoreProtocol.CMD_GET_BINAURAL_INFO,
                    OneMoreProtocol.CMD_GET_LISTEN_MODE,
                    OneMoreProtocol.CMD_GET_CONNECTION_MODE,
                    OneMoreProtocol.CMD_GET_DUAL_DEVICE,
                    OneMoreProtocol.CMD_GET_SPATIAL_AUDIO,
                    OneMoreProtocol.CMD_GET_PRESET_SOUND,
                    OneMoreProtocol.CMD_GET_EQ_PARAMETERS
            });
        }
    }

    private void failConnect(int myGen, String message) {
        synchronized (lock) {
            if (myGen != generation) return;
            connecting = false;
            connected = false;
            pinnedManualAddress = "";
            boolean hm = family == FAMILY_HEYMELODY;
            lastError = message + (hm
                    ? "。请确认耳机已开机、已配对；若手机装有 OPPO 欢律 / realme Link 或系统自带的耳机控制页面，请先关闭（会占用耳机的蓝牙控制通道），并关闭其他手机的连接"
                    : "。请确认耳机已开机、已配对；若手机装有 1MORE 官方 App，请先强行停止或卸载（官方 App 会占用耳机的蓝牙控制通道），并关闭其他手机的连接");
            connectStage = "";
        }
        log(message);
        toast("连接失败，请查看页面上的错误提示");
        notifyState();
    }

    private void startReader(BluetoothSocket s, int myGen, boolean hmFamily) {
        Thread t = new Thread(() -> {
            // 连接建立时固定协议族，避免随后的快速切换设备影响当前 reader 的解析器
            final boolean hm = hmFamily;
            OneMoreProtocol.FrameParser parser = hm ? null : new OneMoreProtocol.FrameParser();
            HeyMelodyProtocol.FrameParser hmParser = hm ? new HeyMelodyProtocol.FrameParser() : null;
            byte[] buf = new byte[512];
            try {
                InputStream in = s.getInputStream();
                while (workerRunning && socket == s) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    if (n == 0) continue;
                    List<OneMoreProtocol.Frame> frames;
                    if (hm) {
                        frames = new ArrayList<>();
                        for (HeyMelodyProtocol.Frame hf : hmParser.feed(buf, 0, n)) {
                            frames.add(new OneMoreProtocol.Frame(hf.command, hf.payload));
                        }
                    } else {
                        frames = parser.feed(buf, 0, n);
                    }
                    if (frames.isEmpty()) {
                        // 原始收包日志：解析器没能拆出帧时把字节打出来，便于判断是耳机没回还是帧头/格式不符
                        log("RX原始 " + HeyMelodyProtocol.hexHead(java.util.Arrays.copyOfRange(buf, 0, n), 48));
                    }
                    for (OneMoreProtocol.Frame f : frames) incoming.offer(f);
                }
            } catch (IOException e) {
                log("读取线程结束: " + e.getMessage());
            } catch (Exception e) {
                log("读取线程异常: " + e);
            }
            boolean lost = false;
            boolean shortLived = false;
            BluetoothSocket cur = null;
            synchronized (lock) {
                if (myGen == generation && socket == s && connected) {
                    lost = true;
                    shortLived = SystemClock.elapsedRealtime() - connectedAtMs < 3000;
                    if (shortLived) recordAutoShortLivedFailureLocked();
                    connected = false;
                    connecting = false;
                    cur = socket;
                    socket = null;
                    out = null;
                    battery = -1;
                    listenMode = -1;
                    connectionMode = -1;
                    spatial = -1;
                    dual = -1;
                    preset = -1;
                    eq = null;
                    resetHmStateLocked();
                    boolean wasHm = family == FAMILY_HEYMELODY;
                    lastError = shortLived
                            ? (wasHm
                                    ? "连接到耳机后立即被断开：耳机的蓝牙控制通道可能被其他 App 或设备占用，请关闭 OPPO 欢律 / realme Link / 系统耳机控制页面后重试"
                                    : "连接到耳机后立即被断开：耳机的蓝牙控制通道可能被其他 App 或设备占用，请关闭其他设备上的 1MORE App 后重试")
                            : "连接已断开";
                    connectStage = "";
                }
            }
            if (lost) {
                closeQuietly(cur);
                log("连接已断开");
                if (shortLived) {
                    toast("连接被耳机立即断开，请查看页面提示");
                    notifyState();
                    scheduleAutoRetryAfterCooldown();
                } else {
                    toast("耳机连接已断开，正在尝试自动重连…");
                    notifyState();
                    scheduleReconnect();
                }
            }
        }, "sono-reader");
        t.setDaemon(true);
        readerThread = t;
        t.start();
    }

    private void handleIoLoss(BluetoothSocket s, IOException e) {
        boolean lost = false;
        boolean shortLived = false;
        BluetoothSocket cur = null;
        synchronized (lock) {
            if (socket == s && connected) {
                lost = true;
                shortLived = SystemClock.elapsedRealtime() - connectedAtMs < 3000;
                if (shortLived) recordAutoShortLivedFailureLocked();
                connected = false;
                connecting = false;
                cur = socket;
                socket = null;
                out = null;
                battery = -1;
                listenMode = -1;
                connectionMode = -1;
                spatial = -1;
                dual = -1;
                preset = -1;
                eq = null;
                resetHmStateLocked();
                boolean hm = family == FAMILY_HEYMELODY;
                connectStage = "";
                lastError = shortLived
                        ? (hm
                                ? "连接到耳机后立即被断开：耳机的蓝牙控制通道可能被其他 App 或设备占用，请关闭 OPPO 欢律 / realme Link / 系统耳机控制页面后重试"
                                : "连接到耳机后立即被断开：耳机的蓝牙控制通道可能被其他 App 或设备占用，请关闭其他设备上的 1MORE App 后重试")
                        : "连接已断开：" + e.getMessage();
            }
        }
        if (lost) {
            closeQuietly(cur);
            log("连接已断开：" + e.getMessage());
            if (shortLived) {
                toast("连接被耳机立即断开，请查看页面提示");
                notifyState();
                scheduleAutoRetryAfterCooldown();
            } else {
                toast("耳机连接已断开，正在尝试自动重连…");
                notifyState();
                scheduleReconnect();
            }
        }
    }

    /** 链路意外断开后延迟 1.5 秒尝试重连一次（仅对已保存且已配对的设备；手动断开不会走这里）。 */
    private void scheduleReconnect() {
        if (shutDown) return;
        final String addr;
        final int forGen;
        synchronized (lock) {
            addr = deviceAddress;
            forGen = generation;
        }
        if (addr == null || addr.isEmpty()) return;
        cancelPendingReconnect();
        Runnable r = () -> {
            reconnectRunnable = null;
            if (shutDown || connected || connecting || userDisconnected) return;
            if (forGen != generation) return; // 期间发生过新的连接/断开操作，旧重连作废
            autoConnectIfPossible();
        };
        reconnectRunnable = r;
        mainHandler.postDelayed(r, 1500);
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    // =================== 广播接收（搜索 / 配对） ===================

    private final BroadcastReceiver bleReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (action == null) return;
            if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null) return;
                String a;
                String n = null;
                try {
                    a = d.getAddress();
                    n = d.getName();
                } catch (Exception e) {
                    return;
                }
                if (a == null || n == null || n.trim().isEmpty()) return;
                synchronized (lock) {
                    scanFound.put(a, n);
                }
                notifyState();
            } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                synchronized (lock) {
                    scanning = false;
                }
                notifyState();
            } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                refreshBonded();
                refreshActiveAudioCache();
                notifyState();
                if (st == BluetoothAdapter.STATE_ON) {
                    mainHandler.postDelayed(() -> {
                        if (shutDown || connected || connecting || userDisconnected) return;
                        autoConnectIfPossible();
                    }, 700);
                } else if (st == BluetoothAdapter.STATE_OFF || st == BluetoothAdapter.STATE_TURNING_OFF) {
                    synchronized (lock) {
                        preferredActiveAddress = "";
                        if (!connecting) {
                            lastError = "";
                            connectStage = "";
                        }
                    }
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                refreshActiveAudioCache();
                if (d == null || !isSupportedDevice(d)) {
                    notifyState();
                    return;
                }
                String a = null;
                try {
                    a = d.getAddress();
                } catch (Exception e) {
                    return;
                }
                // 耳机开机/重新建好蓝牙链路（如切换 LDAC/连接模式后耳机重启蓝牙）后自动接管
                scheduleAutoSelectActive("蓝牙链路已连接", a, false, 900);
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                String a = null;
                try {
                    a = d == null ? null : d.getAddress();
                } catch (Exception ignored) {
                }
                refreshActiveAudioCache();
                synchronized (lock) {
                    if (a != null && !a.isEmpty()) {
                        final String gone = a;
                        activeAudioCache.removeIf(x -> x != null && x.equalsIgnoreCase(gone));
                    }
                    if (preferredActiveAddress != null && !preferredActiveAddress.isEmpty()
                            && !HeadsetSelector.containsIgnoreCase(activeAudioCache, preferredActiveAddress)) {
                        preferredActiveAddress = "";
                    }
                }
                notifyState();
                scheduleAutoSelectActive("蓝牙链路已断开", null, false, 700);
            } else if (ACTION_A2DP_ACTIVE_DEVICE_CHANGED.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null) return;
                String a;
                try {
                    a = d.getAddress();
                } catch (Exception e) {
                    return;
                }
                synchronized (lock) {
                    preferredActiveAddress = a == null ? "" : a;
                }
                refreshActiveAudioCache();
                if (isSupportedDevice(d)) {
                    // 系统媒体输出切换（双连接时尤其重要）：优先采用事件里的实际输出设备
                    scheduleAutoSelectActive("系统媒体输出已切换", a, true, 300);
                } else {
                    notifyState();
                }
            } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null) return;
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                String a = null;
                try {
                    a = d.getAddress();
                } catch (Exception e) {
                    return;
                }
                refreshActiveAudioCache();
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    if (!isSupportedDevice(d)) {
                        notifyState();
                        return;
                    }
                    synchronized (lock) {
                        preferredActiveAddress = a == null ? "" : a;
                    }
                    // 手机音频连接到另一副支持的耳机时自动切换控制通道，无需手动进设备页点选
                    scheduleAutoSelectActive("蓝牙音频已连接", a, true, 500);
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    synchronized (lock) {
                        if (a != null && !a.isEmpty()) {
                            final String gone = a;
                            activeAudioCache.removeIf(x -> x != null && x.equalsIgnoreCase(gone));
                        }
                        if (a != null && !a.isEmpty() && a.equalsIgnoreCase(preferredActiveAddress)) {
                            preferredActiveAddress = "";
                        }
                    }
                    notifyState();
                    scheduleAutoSelectActive("蓝牙音频已断开", null, false, 600);
                } else {
                    notifyState();
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                if (d == null) return;
                if (state == BluetoothDevice.BOND_BONDED) {
                    refreshBonded();
                    String pending;
                    String addr = null;
                    try {
                        addr = d.getAddress();
                    } catch (Exception ignored) {
                    }
                    synchronized (lock) {
                        pending = pendingBondAddress;
                        if (pending != null && pending.equals(addr)) pendingBondAddress = null;
                    }
                    if (pending != null && pending.equals(addr)) {
                        connect(pending);
                    } else {
                        toast("设备已配对");
                    }
                    notifyState();
                } else if (state == BluetoothDevice.BOND_NONE) {
                    String pending;
                    String addr = null;
                    try {
                        addr = d.getAddress();
                    } catch (Exception ignored) {
                    }
                    synchronized (lock) {
                        pending = pendingBondAddress;
                        if (pending != null && pending.equals(addr)) pendingBondAddress = null;
                    }
                    if (pending != null) {
                        toast("配对未完成，请重试");
                    }
                }
            }
        }
    };

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerBleReceiver() {
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        f.addAction(ACTION_A2DP_ACTIVE_DEVICE_CHANGED);
        f.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // 蓝牙广播由蓝牙系统服务（高权限应用）发出：API 33+ 必须用 EXPORTED 才能收到，
                // NOT_EXPORTED 会静默丢弃 ACL/A2DP/媒体输出切换事件
                context.registerReceiver(bleReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(bleReceiver, f);
            }
            receiverRegistered = true;
            log("蓝牙状态监听已注册");
        } catch (Exception e) {
            log("注册蓝牙广播失败: " + e);
        }
    }

    private void unregisterBleReceiver() {
        if (!receiverRegistered) return;
        try {
            context.unregisterReceiver(bleReceiver);
        } catch (Exception ignored) {
        }
        receiverRegistered = false;
    }

    private void refreshBonded() {
        if (adapter == null || !hasConnectPermission()) return;
        LinkedHashMap<String, String> pri = new LinkedHashMap<>();
        LinkedHashMap<String, String> rest = new LinkedHashMap<>();
        try {
            Set<BluetoothDevice> set = adapter.getBondedDevices();
            if (set != null) {
                for (BluetoothDevice d : set) {
                    String a = d.getAddress();
                    String n = null;
                    try {
                        n = d.getName();
                    } catch (Exception ignored) {
                    }
                    if (n == null || n.trim().isEmpty()) n = "未命名设备";
                    String upper = n.toUpperCase(Locale.ROOT);
                    if (upper.contains("1MORE") || upper.contains("SONOFLOW")
                            || upper.contains("ENCO") || upper.contains("OPPO")
                            || upper.contains("ONEPLUS") || upper.contains("REALME")) pri.put(a, n);
                    else rest.put(a, n);
                }
            }
        } catch (Exception e) {
            log("读取已配对设备失败: " + e.getMessage());
        }
        synchronized (lock) {
            bondedMap.clear();
            bondedMap.putAll(pri);
            bondedMap.putAll(rest);
        }
    }
}