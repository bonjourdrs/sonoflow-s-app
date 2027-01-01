package com.doubao.sonoflow.app;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * SonoFlow S 独立控制 App 宿主：本地 WebView 页面 + JS 桥 + 蓝牙权限流程。
 * 连接由前台服务 SonoService 持有（桌面小组件/磁贴/通知也要用），Activity 仅绑定并展示。
 * 全程离线（不申请 INTERNET 权限），只通过经典蓝牙 SPP 与耳机通信。
 */
public class MainActivity extends Activity implements SonoController.Listener {
    private static final String TAG = "SonoFlowS";
    private static final int REQ_PERMISSIONS = 4201;
    private static final int REQ_ENABLE_BT = 4202;
    private static final int REQ_NOTIFICATIONS = 4203;

    private WebView webView;
    private volatile SonoController controller;
    private SonoService service;
    private boolean bound = false;
    private boolean started = false;
    private boolean permissionsReady = false;
    private boolean askedNotificationPermission = false;

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((SonoService.LocalBinder) binder).getService();
            controller = service.getController();
            service.setExitRequester(MainActivity.this::exitFromAutoTimeout);
            if (started) {
                service.setActivityListener(MainActivity.this);
                if (controller != null) controller.refreshBondedAndNotify();
            }
            if (permissionsReady) afterPermissions();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            controller = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applySystemTheme();

        bound = bindService(new Intent(this, SonoService.class), serviceConn, BIND_AUTO_CREATE);

        webView = new WebView(this);
        webView.setBackgroundColor(getColor(R.color.window_bg));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        webView.addJavascriptInterface(new SonoBridge(this), "SonoBridge");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // 仅放行本地 file:// 资产页，拦截一切 http/https 等外部跳转
                android.net.Uri uri = request == null ? null : request.getUrl();
                String scheme = uri == null ? null : uri.getScheme();
                return !"file".equalsIgnoreCase(scheme);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                applyWebTheme();
                SonoController c = controller;
                if (c != null) c.refreshBondedAndNotify();
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i(TAG, "JS: " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });
        setContentView(webView);
        webView.loadUrl("file:///android_asset/public/index.html");

        ensurePermissionsThenConnect();
    }

    SonoController getController() {
        return controller;
    }

    private void exitFromAutoTimeout() {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            finishAndRemoveTask();
        });
    }

    // ---------- 明暗主题（跟随系统，不重建 Activity） ----------

    private boolean isNightMode() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private void applySystemTheme() {
        boolean night = isNightMode();
        int bg = getColor(R.color.window_bg);
        Window window = getWindow();
        window.setStatusBarColor(bg);
        window.setNavigationBarColor(bg);
        View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        if (night) {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        } else {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        decor.setSystemUiVisibility(flags);
        if (webView != null) {
            webView.setBackgroundColor(bg);
            applyWebTheme();
        }
    }

    private void applyWebTheme() {
        if (webView == null) return;
        String theme = isNightMode() ? "dark" : "light";
        webView.evaluateJavascript("window.sonoApplyTheme&&window.sonoApplyTheme('" + theme + "');", null);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applySystemTheme();
    }

    // ---------- SonoController.Listener（均在主线程回调） ----------

    @Override
    public void onState(String json) {
        if (webView == null) return;
        // 必须把状态 JSON 作为 JS 字符串传入：直接拼 {"connected":...} 会变成 JS 对象，
        // 前端 JSON.parse(object) 拿到 "[object Object]" 报错，导致所有状态推送（电量、模式等）都丢失
        webView.evaluateJavascript("window.__onSonoState&&window.__onSonoState(" + JSONObject.quote(json) + ");", null);
    }

    @Override
    public void onToast(String message) {
        if (webView == null) return;
        webView.evaluateJavascript("window.__onSonoToast&&window.__onSonoToast("
                + JSONObject.quote(message) + ");", null);
    }

    // ---------- 权限与蓝牙开关 ----------

    private void ensurePermissionsThenConnect() {
        List<String> req = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_PERMISSIONS);
            return;
        }
        afterPermissions();
    }

    private void maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || askedNotificationPermission) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        askedNotificationPermission = true;
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
    }

    private void afterPermissions() {
        permissionsReady = true;
        maybeRequestNotificationPermission();
        SonoService.start(this);
        SonoController c = controller;
        if (c == null) return;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            c.reportNoBluetooth();
            return;
        }
        boolean enabled = false;
        try {
            enabled = adapter.isEnabled();
        } catch (Exception ignored) {
        }
        if (!enabled) {
            requestEnableBluetooth();
            return;
        }
        c.refreshBondedAndNotify();
        c.autoConnectIfPossible();
    }

    private void resumeController() {
        SonoController c = controller;
        if (c == null) return;
        c.onHostResume();
    }

    void requestEnableBluetooth() {
        runOnUiThread(() -> {
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT);
            } catch (Exception e) {
                Log.w(TAG, "request enable bluetooth failed", e);
            }
        });
    }

    void openBluetoothSettings() {
        runOnUiThread(() -> {
            try {
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            } catch (Exception e) {
                Log.w(TAG, "open bluetooth settings failed", e);
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATIONS) return;
        if (requestCode != REQ_PERMISSIONS) return;
        boolean all = true;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) all = false;
        }
        if (!all) {
            Toast.makeText(this, "未授予蓝牙权限，无法连接耳机", Toast.LENGTH_LONG).show();
            showPermissionDialog();
            return;
        }
        afterPermissions();
    }

    private void showPermissionDialog() {
        if (isFinishing() || isDestroyed()) return;
        try {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("需要蓝牙权限")
                    .setMessage("请在系统设置中为「耳机控制」开启「附近的设备」权限（Android 11 及以下为「位置信息」），才能搜索并连接耳机。")
                    .setPositiveButton("去设置", (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception e) {
                            openBluetoothSettings();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ENABLE_BT) {
            if (resultCode == RESULT_OK) {
                afterPermissions();
            } else {
                Toast.makeText(this, "蓝牙未开启", Toast.LENGTH_SHORT).show();
            }
        }
    }

    // ---------- 生命周期 ----------

    private boolean hasBluetoothPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        if (hasBluetoothPermission()) SonoService.start(this);
        if (service != null) {
            service.setActivityListener(this);
            SonoController c = controller;
            if (c != null) c.refreshBondedAndNotify();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applySystemTheme();
        resumeController();
    }

    @Override
    protected void onStop() {
        started = false;
        if (service != null) service.setActivityListener(null);
        super.onStop();
    }

    // ---------- 返回键 ----------

    @Override
    public void onBackPressed() {
        if (webView == null) {
            super.onBackPressed();
            return;
        }
        webView.evaluateJavascript("(window.__handleBack&&window.__handleBack())?1:0", value -> {
            if (!"1".equals(value)) finish();
        });
    }

    @Override
    protected void onDestroy() {
        if (service != null) {
            service.setActivityListener(null);
            service.setExitRequester(null);
        }
        if (bound) {
            try {
                unbindService(serviceConn);
            } catch (Exception ignored) {
            }
            bound = false;
        }
        service = null;
        controller = null;
        if (webView != null) {
            webView.removeJavascriptInterface("SonoBridge");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}