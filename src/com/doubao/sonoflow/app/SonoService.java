package com.doubao.sonoflow.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * 前台服务：持有唯一的 SonoController，保证 App 退到后台/桌面卡片操作时控制通道仍可用，
 * 同时维护常驻通知（状态 + 快捷动作）、桌面小组件和快捷设置磁贴。
 */
public class SonoService extends Service implements SonoController.Listener {
    static final String ACTION_START = "com.doubao.sonoflow.app.action.START";
    static final String ACTION_CONNECT = "com.doubao.sonoflow.app.action.CONNECT";
    static final String ACTION_SET_LISTEN = "com.doubao.sonoflow.app.action.SET_LISTEN";
    static final String ACTION_SET_SPATIAL = "com.doubao.sonoflow.app.action.SET_SPATIAL";
    static final String ACTION_SET_LDAC = "com.doubao.sonoflow.app.action.SET_LDAC";
    static final String ACTION_SET_GAME = "com.doubao.sonoflow.app.action.SET_GAME";
    static final String ACTION_STOP = "com.doubao.sonoflow.app.action.STOP";
    static final String EXTRA_MODE = "mode";
    static final String EXTRA_ON = "on";

    private static final String TAG = "SonoFlowS";
    private static final String CHANNEL_ID = "sono_foreground";
    private static final int NOTIF_ID = 1001;
    private static final int REQ_OPEN = 2000;
    private static final int REQ_STOP = 2001;
    private static final int REQ_NOTIF_LISTEN = 2002;
    private static final int REQ_NOTIF_SPATIAL = 2003;
    private static final int REQ_NOTIF_CONNECT = 2004;
    private static final long AUTO_EXIT_DELAY_MS = 5 * 60 * 1000L;

    class LocalBinder extends Binder {
        SonoService getService() {
            return SonoService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private SonoController controller;
    private SonoController.Listener activityListener;
    private boolean stopping = false;
    private String lastVisualSig = "";
    private int lastNightMode = -1;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable exitRequester;
    private boolean autoExitArmed = false;
    private boolean autoExitDeferred = false;

    private final Runnable autoExitRunnable = new Runnable() {
        @Override
        public void run() {
            autoExitArmed = false;
            if (stopping) return;
            // 若连接刚建立但状态回调尚未送达，以控制器实时状态为准，避免临界点误退
            if (controller != null && controller.isConnectedNow()) return;
            // 正在连接时顺延一个计时周期，避免在连接进行中掐断刚发起的连接；最多顺延一次，防止异常状态导致永不退出
            if (controller != null && controller.isConnectingNow() && !autoExitDeferred) {
                autoExitDeferred = true;
                Log.i(TAG, "auto exit deferred: connection in progress");
                armAutoExit();
                return;
            }
            Log.i(TAG, "auto exit: headphone not connected for 5 minutes");
            Runnable r = exitRequester;
            if (r != null) {
                try {
                    r.run();
                } catch (Exception e) {
                    Log.w(TAG, "request exit failed", e);
                }
            }
            stopBackground();
        }
    };
    private int pendingListen = -1;
    private int pendingSpatial = -1;
    private int pendingHighQuality = -1;
    private int pendingGame = -1;

    static void start(Context context) {
        Intent i = new Intent(context, SonoService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
        else context.startService(i);
    }

    static PendingIntent pendingIntent(Context context, Intent intent, int requestCode) {
        intent.setClass(context, SonoService.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= 26) {
            return PendingIntent.getForegroundService(context, requestCode, intent, flags);
        }
        return PendingIntent.getService(context, requestCode, intent, flags);
    }

    static PendingIntent openAppIntent(Context context, int requestCode) {
        Intent i = new Intent(context, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(context, requestCode, i, flags);
    }

    static void requestTileUpdates(Context context) {
        try {
            ComponentName[] tiles = {
                    new ComponentName(context, ListenTileService.class),
                    new ComponentName(context, SpatialTileService.class)
            };
            for (ComponentName cn : tiles) {
                try {
                    TileService.requestListeningState(context, cn);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        lastNightMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        createChannel();
        controller = new SonoController(this, this);
        armAutoExit();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 系统切换明暗模式时，服务常驻期间立即重绘桌面卡片与通知，避免旧配色停留到下次状态变化；
        // 字体、语言等无关配置变化不触发多余重绘。
        int nightMode = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (nightMode == lastNightMode) return;
        lastNightMode = nightMode;
        try {
            SonoWidgetProvider.updateAll(this);
        } catch (Exception e) {
            Log.w(TAG, "update widgets on config change failed", e);
        }
        if (stopping) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(SonoStateCache.load(this)));
        } catch (Exception e) {
            Log.w(TAG, "update notification on config change failed", e);
        }
        requestTileUpdates(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        stopping = false;
        // 所有入口（App 前台、卡片、磁贴、通知动作）都会先进入前台，保证 5 秒内完成 startForeground
        startForeground(NOTIF_ID, buildNotification(parse(controller.buildStateJson())));
        if (ACTION_STOP.equals(action)) {
            stopBackground();
            return START_NOT_STICKY;
        }
        updateAutoExitForState(parse(controller.buildStateJson()));
        handleAction(action, intent);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        cancelAutoExit();
        exitRequester = null;
        if (controller != null) controller.shutdown();
        super.onDestroy();
    }

    SonoController getController() {
        return controller;
    }

    void setActivityListener(SonoController.Listener listener) {
        activityListener = listener;
    }

    /** 由 MainActivity 注册：连续 5 分钟未连接耳机时用于关闭界面并移除任务。 */
    void setExitRequester(Runnable requester) {
        exitRequester = requester;
    }

    private void armAutoExit() {
        if (stopping || autoExitArmed) return;
        autoExitArmed = true;
        mainHandler.removeCallbacks(autoExitRunnable);
        mainHandler.postDelayed(autoExitRunnable, AUTO_EXIT_DELAY_MS);
    }

    private void cancelAutoExit() {
        autoExitArmed = false;
        autoExitDeferred = false;
        mainHandler.removeCallbacks(autoExitRunnable);
    }

    private void updateAutoExitForState(JSONObject o) {
        if (o != null && o.optBoolean("connected", false)) cancelAutoExit();
        else armAutoExit();
    }

    // ---------- 动作分发 ----------

    private void handleAction(String action, Intent intent) {
        if (action == null) return;
        if (ACTION_START.equals(action)) {
            controller.autoConnectIfPossible();
        } else if (ACTION_CONNECT.equals(action)) {
            if (!controller.isConnectedNow() && !controller.isConnectingNow()) {
                if (!controller.forceConnectSaved()) {
                    toastToUser("无法自动连接，请打开 App 检查蓝牙与配对");
                }
            }
        } else if (ACTION_SET_LISTEN.equals(action)) {
            int mode = intent.getIntExtra(EXTRA_MODE, -1);
            if (mode == OneMoreProtocol.LISTEN_OFF || mode == OneMoreProtocol.LISTEN_ANC
                    || mode == OneMoreProtocol.LISTEN_TRANSPARENT) {
                dispatchListen(mode);
            }
        } else if (ACTION_SET_SPATIAL.equals(action)) {
            dispatchSpatial(intent.getBooleanExtra(EXTRA_ON, false) ? 1 : 0);
        } else if (ACTION_SET_LDAC.equals(action)) {
            dispatchHighQuality(intent.getBooleanExtra(EXTRA_ON, false));
        } else if (ACTION_SET_GAME.equals(action)) {
            dispatchGame(intent.getBooleanExtra(EXTRA_ON, false));
        }
    }

    private void dispatchListen(int mode) {
        if (controller.isConnectedNow()) {
            controller.setListenMode(mode);
            return;
        }
        if (prepareConnectForAction()) {
            pendingListen = mode;
            toastToUser("正在连接耳机，连接后自动执行");
        }
    }

    private void dispatchSpatial(int on) {
        if (controller.isConnectedNow()) {
            controller.setSpatial(on == 1);
            return;
        }
        if (prepareConnectForAction()) {
            pendingSpatial = on;
            toastToUser("正在连接耳机，连接后自动执行");
        }
    }

    private void dispatchHighQuality(boolean on) {
        if (controller.isConnectedNow()) {
            controller.setHighQualityAudio(on);
            return;
        }
        if (prepareConnectForAction()) {
            pendingHighQuality = on ? 1 : 0;
            toastToUser("正在连接耳机，连接后自动执行");
        }
    }

    private void dispatchGame(boolean on) {
        if (controller.isConnectedNow()) {
            controller.setGameMode(on);
            return;
        }
        if (prepareConnectForAction()) {
            pendingGame = on ? 1 : 0;
            toastToUser("正在连接耳机，连接后自动执行");
        }
    }

    private boolean prepareConnectForAction() {
        if (controller.isConnectingNow()) return true;
        if (controller.forceConnectSaved()) return true;
        toastToUser("无法自动连接，请打开耳机控制检查蓝牙与配对");
        return false;
    }

    private void clearPending() {
        pendingListen = -1;
        pendingSpatial = -1;
        pendingHighQuality = -1;
        pendingGame = -1;
    }

    private void runPendingIfReady(JSONObject o) {
        if (!o.optBoolean("connected", false)) return;
        // OPPO/HeyMelody 以初始化 ready 标记为准（可选功能不支持时相关字段可能保持 -1/缺省）；
        // 1MORE 继续等首轮状态回读完成，确保 LDAC/空间音效互斥判断基于耳机真实状态。
        boolean hm = "heymelody".equals(o.optString("platform", "onemore"));
        if (hm) {
            if (!o.optBoolean("ready", false)) return;
        } else if (o.optInt("listenMode", -1) == -1 || o.optInt("connectionMode", -1) == -1
                || o.optInt("spatial", -1) == -1) {
            return;
        }
        int l = pendingListen;
        int s = pendingSpatial;
        int hq = pendingHighQuality;
        int g = pendingGame;
        clearPending();
        if (l >= 0) controller.setListenMode(l);
        if (s >= 0) controller.setSpatial(s == 1);
        if (hq >= 0) controller.setHighQualityAudio(hq == 1);
        if (g >= 0) controller.setGameMode(g == 1);
    }

    private void stopBackground() {
        cancelAutoExit();
        stopping = true;
        clearPending();
        if (controller != null) controller.disconnectForBackgroundStop();
        // 断开后的状态回调会被 stopping 守卫忽略，这里主动把“未连接”写入缓存并刷新卡片/磁贴
        publishStoppedState();
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private void publishStoppedState() {
        JSONObject off = new JSONObject();
        try {
            off.put("connected", false);
            off.put("connecting", false);
            off.put("battery", -1);
            off.put("listenMode", -1);
            off.put("connectionMode", -1);
            off.put("spatial", -1);
            off.put("spatialMode", -1);
            off.put("hiRes", -1);
            off.put("gameMode", -1);
            off.put("deviceName", "");
            off.put("model", "");
            off.put("platform", "onemore");
            off.put("features", new JSONObject());
            off.put("lastError", "");
        } catch (Exception ignored) {
        }
        SonoStateCache.save(this, off);
        lastVisualSig = "";
        try {
            SonoWidgetProvider.updateAll(this);
        } catch (Exception e) {
            Log.w(TAG, "update widgets failed", e);
        }
        requestTileUpdates(this);
    }

    // ---------- SonoController.Listener（主线程） ----------

    @Override
    public void onState(String json) {
        JSONObject o = parse(json);
        if (!stopping) {
            updateAutoExitForState(o);
            updateVisualsIfChanged(o);
            runPendingIfReady(o);
            if (!o.optBoolean("connected", false) && !o.optBoolean("connecting", false)
                    && !o.optString("lastError", "").isEmpty()) {
                clearPending();
            }
        }
        SonoController.Listener l = activityListener;
        if (l != null) l.onState(json);
    }

    @Override
    public void onToast(String message) {
        SonoController.Listener l = activityListener;
        if (l != null) {
            l.onToast(message);
        } else {
            Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
        }
    }

    private void toastToUser(String message) {
        onToast(message);
    }

    private void updateVisualsIfChanged(JSONObject o) {
        JSONObject features = o.optJSONObject("features");
        String sig = o.optBoolean("connected", false) + "|" + o.optBoolean("connecting", false)
                + "|" + o.optInt("battery", -1) + "|" + o.optInt("listenMode", -1)
                + "|" + o.optInt("ancLevel", -1)
                + "|" + o.optInt("connectionMode", -1) + "|" + o.optInt("spatial", -1)
                + "|" + o.optInt("spatialMode", -1)
                + "|" + o.optInt("hiRes", -1) + "|" + o.optInt("gameMode", -1)
                + "|" + o.optInt("dual", -1) + "|" + o.optInt("preset", -1)
                + "|" + o.optString("lastError", "") + "|" + o.optString("deviceName", "")
                + "|" + o.optString("model", "") + "|" + o.optString("platform", "")
                + "|" + (features == null ? "" : features.toString());
        if (sig.equals(lastVisualSig)) return;
        lastVisualSig = sig;
        SonoStateCache.save(this, o);
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(o));
        } catch (Exception e) {
            Log.w(TAG, "update notification failed", e);
        }
        try {
            SonoWidgetProvider.updateAll(this);
        } catch (Exception e) {
            Log.w(TAG, "update widgets failed", e);
        }
        requestTileUpdates(this);
    }

    // ---------- 通知 ----------

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "耳机后台控制", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("保持与耳机的控制连接，并在通知栏显示电量与快捷开关");
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    private static JSONObject parse(String json) {
        try {
            return new JSONObject(json == null ? "{}" : json);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String listenName(int mode) {
        if (mode == OneMoreProtocol.LISTEN_OFF) return "关闭降噪";
        if (mode == OneMoreProtocol.LISTEN_ANC) return "降噪";
        if (mode == OneMoreProtocol.LISTEN_TRANSPARENT) return "通透";
        return "降噪模式";
    }

    private Notification buildNotification(JSONObject o) {
        boolean connected = o.optBoolean("connected", false);
        boolean connecting = o.optBoolean("connecting", false);
        int battery = o.optInt("battery", -1);
        int listen = o.optInt("listenMode", -1);
        int connMode = o.optInt("connectionMode", -1);
        int spatial = o.optInt("spatial", -1);
        int hiRes = o.optInt("hiRes", -1);
        int game = o.optInt("gameMode", -1);

        JSONObject features = o.optJSONObject("features");
        JSONObject spatialF = features == null ? null : features.optJSONObject("spatial");
        JSONObject audioQualityF = features == null ? null : features.optJSONObject("audioQuality");
        boolean spatialSupported = spatialF != null && spatialF.optBoolean("supported", false);
        boolean highQualitySupported = audioQualityF != null && audioQualityF.optBoolean("supported", false);
        String highQualityLabel = audioQualityF == null ? "" : audioQualityF.optString("label", "");
        String model = o.optString("model", "");
        if (model.isEmpty()) model = o.optString("deviceName", "");
        if (model.isEmpty()) model = "耳机";
        String title;
        StringBuilder text = new StringBuilder();
        if (connected) {
            title = model + " · " + (battery >= 0 ? battery + "%" : "已连接");
            text.append(listenName(listen));
            if (spatialSupported) {
                text.append(" · 空间音效").append(spatial == 1 ? "开" : "关");
            }
            if (highQualitySupported && hiRes == 1) text.append(" · ").append(highQualityLabel);
            if (game == 1) text.append(" · 游戏模式");
            if (!(highQualitySupported && hiRes == 1) && game != 1 && connMode >= 0) {
                text.append(" · 标准连接");
            }
        } else if (connecting) {
            title = model + " · 正在连接…";
            text.append("正在建立蓝牙控制通道");
        } else {
            title = model + " · 未连接";
            if (!o.optString("lastError", "").isEmpty()) text.append("连接失败，点按打开 App 查看");
            else text.append("点按打开 App 连接耳机");
        }

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_sono)
                .setContentTitle(title)
                .setContentText(text.toString())
                .setContentIntent(openAppIntent(this, REQ_OPEN))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setColor(getColor(R.color.accent));
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }

        int stopReq = REQ_STOP;
        if (connected) {
            int nextListen = listen == OneMoreProtocol.LISTEN_ANC
                    ? OneMoreProtocol.LISTEN_TRANSPARENT
                    : (listen == OneMoreProtocol.LISTEN_TRANSPARENT
                    ? OneMoreProtocol.LISTEN_OFF : OneMoreProtocol.LISTEN_ANC);
            Intent li = new Intent(this, SonoService.class).setAction(ACTION_SET_LISTEN)
                    .putExtra(EXTRA_MODE, nextListen);
            b.addAction(R.drawable.ic_tile_anc, "切换降噪", pendingIntent(this, li, REQ_NOTIF_LISTEN));

            if (spatialSupported) {
                Intent si = new Intent(this, SonoService.class).setAction(ACTION_SET_SPATIAL)
                        .putExtra(EXTRA_ON, spatial != 1);
                b.addAction(R.drawable.ic_tile_spatial,
                        spatial == 1 ? "关闭空间音效" : "开启空间音效",
                        pendingIntent(this, si, REQ_NOTIF_SPATIAL));
            }
        } else if (!connecting) {
            Intent ci = new Intent(this, SonoService.class).setAction(ACTION_CONNECT);
            b.addAction(R.drawable.ic_stat_sono, "连接耳机", pendingIntent(this, ci, REQ_NOTIF_CONNECT));
        }
        Intent stop = new Intent(this, SonoService.class).setAction(ACTION_STOP);
        b.addAction(R.drawable.ic_stat_sono, "停止后台", pendingIntent(this, stop, stopReq));
        return b.build();
    }
}