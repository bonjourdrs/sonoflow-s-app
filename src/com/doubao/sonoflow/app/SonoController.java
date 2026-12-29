package com.doubao.sonoflow.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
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
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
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
    private static final String PREFS = "sonoflow";
    private static final String KEY_LAST_ADDRESS = "last_address";

    private static final int MAX_LOGS = 120;
    private static final int CONNECT_RETRY_GAP_MS = 700;
    private static final int WRITE_GAP_MS = 55;
    private static final int REPLY_TIMEOUT_MS = 1500;
    private static final int READBACK_DELAY_MS = 250;
    private static final int BATTERY_POLL_MS = 20000;

    private final Context context;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;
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
    private volatile Runnable aclReconnectRunnable;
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

    // ---- 队列 ----
    private final LinkedBlockingQueue<Task> tasks = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<OneMoreProtocol.Frame> incoming = new LinkedBlockingQueue<>();
    private boolean receiverRegistered = false;

    SonoController(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.adapter = BluetoothAdapter.getDefaultAdapter();
        registerBleReceiver();
        refreshBonded();
        Thread worker = new Thread(this::workerLoop, "sono-worker");
        worker.setDaemon(true);
        worker.start();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (workerRunning && connected) {
                    tasks.offer(makeRead(OneMoreProtocol.CMD_GET_BINAURAL_INFO));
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
        if (connected || connecting || userDisconnected) return;
        connectSavedInternal();
    }

    /** 用户从小组件/磁贴/通知主动点按控制时使用：即使是手动断开后的状态也重新连接已保存设备。 */
    boolean forceConnectSaved() {
        if (connected || connecting) return true;
        return connectSavedInternal();
    }

    private boolean connectSavedInternal() {
        if (adapter == null || !hasConnectPermission()) return false;
        String addr = prefs.getString(KEY_LAST_ADDRESS, "");
        if (addr == null || addr.isEmpty()) return false;
        try {
            if (!adapter.isEnabled()) return false;
            BluetoothDevice d = adapter.getRemoteDevice(addr);
            if (d.getBondState() != BluetoothDevice.BOND_BONDED) return false;
            connect(addr);
            return true;
        } catch (Exception e) {
            return false;
        }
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

    void connect(String address) {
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
        try {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (Exception ignored) {
        }
        String name = null;
        try {
            name = dev.getName();
        } catch (Exception ignored) {
        }
        synchronized (lock) {
            if (connecting) {
                toast("正在连接中，请稍候…");
                return;
            }
        }
        BluetoothSocket old;
        BluetoothSocket oldConnecting;
        int myGen;
        synchronized (lock) {
            if (connecting) {
                toast("正在连接中，请稍候…");
                return;
            }
            myGen = ++generation;
            old = socket;
            oldConnecting = connectingSocket;
            connectingSocket = null;
            socket = null;
            out = null;
            connected = false;
            connecting = true;
            deviceAddress = address;
            deviceName = (name != null && !name.isEmpty()) ? name : "1MORE SonoFlow S";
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
            scanning = false;
            seq = 0;
            userDisconnected = false;
        }
        closeQuietly(old);
        closeQuietly(oldConnecting);
        cancelPendingReconnect();
        tasks.clear();
        incoming.clear();
        prefs.edit().putString(KEY_LAST_ADDRESS, address).apply();
        log("准备连接 " + deviceName + " (" + address + ")");
        notifyState();
        tasks.offer(Task.connect(address, myGen));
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
            lastError = "";
            connectStage = "";
        }
        closeQuietly(s);
        closeQuietly(cs);
        if (notify) userDisconnected = true; // 手动断开：禁止回调里已开始执行的自动重连
        cancelPendingReconnect(); // 用户手动断开 / 关闭：取消尚未触发的自动重连
        tasks.clear();
        incoming.clear();
        if (notify) {
            log("已断开连接");
            notifyState();
        }
    }

    private void cancelPendingReconnect() {
        Runnable r = reconnectRunnable;
        reconnectRunnable = null;
        if (r != null) mainHandler.removeCallbacks(r);
        Runnable ar = aclReconnectRunnable;
        aclReconnectRunnable = null;
        if (ar != null) mainHandler.removeCallbacks(ar);
    }

    void refreshAll() {
        if (!requireConnected()) return;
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
        notifyState();
    }

    /** App 回到前台（含从系统设置/权限页返回）：刷新已配对列表与蓝牙状态，必要时自动连接已保存设备。 */
    void onHostResume() {
        refreshBonded();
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
        Task t = makeWrite(OneMoreProtocol.CMD_SET_LISTEN_MODE, new byte[]{(byte) mode}, "切换降噪模式",
                REPLY_TIMEOUT_MS, new int[]{OneMoreProtocol.CMD_GET_LISTEN_MODE});
        // 等耳机确认成功（ack=1）后再提交本地状态，避免拒绝/超时造成界面与设备不一致
        t.onAck = () -> {
            synchronized (lock) {
                listenMode = mode;
            }
            notifyState();
        };
        tasks.offer(t);
    }

    void setConnectionMode(int mode) {
        if (mode != OneMoreProtocol.CONN_STANDARD && mode != OneMoreProtocol.CONN_GAME
                && mode != OneMoreProtocol.CONN_LDAC) {
            return;
        }
        if (!requireConnected()) return;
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
        if (!requireConnected()) return;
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

    void setPreset(int index) {
        if (index < 0 || index > OneMoreProtocol.PRESET_CUSTOM) return;
        if (!requireConnected()) return;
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
        notifyState();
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
            cm.setPrimaryClip(ClipData.newPlainText("SonoFlow S 调试日志", text));
            toast("日志已复制到剪贴板");
        } catch (Exception e) {
            toast("复制失败，请长按日志手动复制");
        }
    }

    String buildStateJson() {
        JSONObject o = new JSONObject();
        synchronized (lock) {
            try {
                o.put("connected", connected);
                o.put("connecting", connecting);
                o.put("deviceAddress", deviceAddress);
                o.put("deviceName", deviceName);
                o.put("battery", battery);
                o.put("listenMode", listenMode);
                o.put("connectionMode", connectionMode);
                o.put("spatial", spatial);
                o.put("dual", dual);
                o.put("preset", preset);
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
                    scanArr.put(it);
                }
                o.put("scanResults", scanArr);

                JSONArray bondedArr = new JSONArray();
                for (Map.Entry<String, String> e : bondedMap.entrySet()) {
                    JSONObject it = new JSONObject();
                    it.put("address", e.getKey());
                    it.put("name", e.getValue());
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
        String connectAddress;
        int generation;
        int[] readBacks;
        Runnable onAck;

        static Task connect(String address, int gen) {
            Task t = new Task();
            t.connectTask = true;
            t.connectAddress = address;
            t.generation = gen;
            return t;
        }
    }

    private Task makeRead(int cmd) {
        Task t = new Task();
        t.cmd = cmd;
        t.payload = cmd == OneMoreProtocol.CMD_GET_EQ_PARAMETERS
                ? OneMoreProtocol.buildEqReadPayload() : OneMoreProtocol.EMPTY;
        t.timeoutMs = REPLY_TIMEOUT_MS;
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
                try {
                    Thread.sleep(t.delayMs);
                } catch (InterruptedException e) {
                    break;
                }
            }
            if (t.connectTask) {
                doConnect(t);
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
        while ((f = incoming.poll()) != null) handleUnsolicited(f);
    }

    private void runTask(Task t) {
        BluetoothSocket s = socket;
        OutputStream o = out;
        final int myGen;
        synchronized (lock) {
            myGen = generation;
        }
        if (!connected || s == null || o == null) {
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
                    if (p.length >= 1) listenMode = p[0] & 0xFF;
                    else changed = false;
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
        // 先直连 RFCOMM 通道 1（绕过 SDP 查询，1MORE 官方 App 的保底方式，耳机 SPP 通道通常就是 1），
        // 失败再回退到标准 SPP UUID 的 secure / insecure 方式。
        final String[] stageNames = {"正在尝试通道 1/3：直连 RFCOMM 通道 1", "正在尝试通道 2/3：标准 SPP", "正在尝试通道 3/3：备用 SPP"};
        final long attemptTimeoutMs = 6000;
        for (int attempt = 1; attempt <= 3; attempt++) {
            synchronized (lock) {
                if (myGen != generation) return;
                connectStage = stageNames[attempt - 1] + "…";
            }
            log(stageNames[attempt - 1] + "…");
            notifyState();
            final BluetoothSocket sock;
            try {
                if (attempt == 1) {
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

            // 把阻塞的 connect() 放到独立守护线程里等待最多 6 秒：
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
                log("通道 " + attempt + " 6 秒内未完成连接，放弃该通道并尝试下一种方式");
            } else {
                last = errRef.get() != null ? errRef.get() : new IOException("未知错误");
                log("连接尝试" + attempt + " 失败: " + last.getMessage());
            }
            closeQuietly(sock);
            s = null;
            connectingSocket = null;
            if (last != null && "缺少蓝牙权限".equals(last.getMessage())) break;
            if (attempt < 3) {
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
        }
        log("已连接 " + deviceName + " (" + address + ")");
        startReader(s, myGen);
        notifyState();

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

    private void failConnect(int myGen, String message) {
        synchronized (lock) {
            if (myGen != generation) return;
            connecting = false;
            connected = false;
            lastError = message + "。请确认耳机已开机、已配对；若手机装有 1MORE 官方 App，请先强行停止或卸载（官方 App 会占用耳机的蓝牙控制通道），并关闭其他手机的连接";
            connectStage = "";
        }
        log(message);
        toast("连接失败，请查看页面上的错误提示");
        notifyState();
    }

    private void startReader(BluetoothSocket s, int myGen) {
        Thread t = new Thread(() -> {
            OneMoreProtocol.FrameParser parser = new OneMoreProtocol.FrameParser();
            byte[] buf = new byte[512];
            try {
                InputStream in = s.getInputStream();
                while (workerRunning && socket == s) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    if (n == 0) continue;
                    List<OneMoreProtocol.Frame> frames = parser.feed(buf, 0, n);
                    if (frames.isEmpty()) {
                        // 原始收包日志：解析器没能拆出帧时把字节打出来，便于判断是耳机没回还是帧头/格式不符
                        log("RX原始 " + OneMoreProtocol.hexHead(java.util.Arrays.copyOfRange(buf, 0, n), 48));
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
                    connected = false;
                    connecting = false;
                    if (shortLived) userDisconnected = true;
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
                    lastError = shortLived
                            ? "连接到耳机后立即被断开：耳机的蓝牙控制通道可能被其他 App 或设备占用，请关闭其他设备上的 1MORE App 后重试"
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
                connected = false;
                connecting = false;
                if (shortLived) userDisconnected = true;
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
                connectStage = "";
                lastError = shortLived
                        ? "连接到耳机后立即被断开：耳机的蓝牙控制通道可能被其他 App 或设备占用，请关闭其他设备上的 1MORE App 后重试"
                        : "连接已断开：" + e.getMessage();
            }
        }
        if (lost) {
            closeQuietly(cur);
            log("连接已断开：" + e.getMessage());
            if (shortLived) {
                toast("连接被耳机立即断开，请查看页面提示");
                notifyState();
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
        synchronized (lock) {
            addr = deviceAddress;
        }
        if (addr == null || addr.isEmpty()) return;
        cancelPendingReconnect();
        Runnable r = () -> {
            reconnectRunnable = null;
            if (shutDown || connected || connecting || userDisconnected) return;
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
                notifyState();
                if (st == BluetoothAdapter.STATE_ON) {
                    mainHandler.postDelayed(() -> {
                        if (shutDown || connected || connecting || userDisconnected) return;
                        autoConnectIfPossible();
                    }, 700);
                } else if (st == BluetoothAdapter.STATE_OFF || st == BluetoothAdapter.STATE_TURNING_OFF) {
                    synchronized (lock) {
                        if (!connecting) {
                            lastError = "";
                            connectStage = "";
                        }
                    }
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null) return;
                String a;
                try {
                    a = d.getAddress();
                } catch (Exception e) {
                    return;
                }
                String saved = prefs.getString(KEY_LAST_ADDRESS, "");
                if (a == null || saved == null || !a.equalsIgnoreCase(saved)) return;
                // 耳机重新建好蓝牙链路（如切换 LDAC/连接模式后耳机重启蓝牙）：控制通道若未连上则自动恢复
                if (!connected && !connecting && !userDisconnected) {
                    Runnable r = () -> {
                        aclReconnectRunnable = null;
                        if (shutDown || connected || connecting || userDisconnected) return;
                        try {
                            if (d.getBondState() != BluetoothDevice.BOND_BONDED) return;
                        } catch (Exception e) {
                            return;
                        }
                        log("耳机蓝牙链路已恢复，重新建立控制连接");
                        connect(a);
                    };
                    aclReconnectRunnable = r;
                    mainHandler.postDelayed(r, 600);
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
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(bleReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(bleReceiver, f);
            }
            receiverRegistered = true;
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
                    if (upper.contains("1MORE") || upper.contains("SONOFLOW")) pri.put(a, n);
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