package com.doubao.sonoflow.app;

import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;

import org.json.JSONObject;

/** 快捷设置磁贴：循环切换 降噪 → 通透 → 关闭，图标和标签显示当前状态。 */
public class ListenTileService extends TileService {
    private static final String TAG = "SonoFlowS";

    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) return;
        JSONObject s = SonoStateCache.load(this);
        boolean connected = s.optBoolean("connected", false);
        boolean connecting = s.optBoolean("connecting", false);
        int listen = s.optInt("listenMode", -1);
        Log.i(TAG, "ListenTile onStartListening connected=" + connected + " connecting=" + connecting
                + " listen=" + listen);
        applyTile(tile, connected, connecting, listen);
    }

    @Override
    public void onClick() {
        super.onClick();
        JSONObject s = SonoStateCache.load(this);
        int listen = s.optInt("listenMode", -1);
        int next = listen == OneMoreProtocol.LISTEN_ANC
                ? OneMoreProtocol.LISTEN_TRANSPARENT
                : (listen == OneMoreProtocol.LISTEN_TRANSPARENT
                ? OneMoreProtocol.LISTEN_OFF : OneMoreProtocol.LISTEN_ANC);
        Log.i(TAG, "ListenTile onClick current=" + listen + " next=" + next);
        Tile tile = getQsTile();
        if (tile != null) {
            // ColorOS 面板展开时不回调 onStartListening：无论当前是否已连接，先按目标状态乐观刷新，
            // 需要时由服务自动拉起并重连，等耳机 ack 后以真实回读为准
            applyTile(tile, true, false, next);
        }
        Intent i = new Intent(this, SonoService.class)
                .setAction(SonoService.ACTION_SET_LISTEN)
                .putExtra(SonoService.EXTRA_MODE, next);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    private void applyTile(Tile tile, boolean connected, boolean connecting, int listen) {
        String label = listenName(listen);
        if (Build.VERSION.SDK_INT >= 29) {
            String sub;
            if (connected) sub = "SonoFlow · " + label;
            else if (connecting) sub = "SonoFlow · 连接中";
            else sub = "SonoFlow · 未连接";
            tile.setSubtitle(sub);
        }
        tile.setLabel(label);
        int state = connected && listen != OneMoreProtocol.LISTEN_OFF
                ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE;
        Log.i(TAG, "ListenTile apply label=" + label + " listen=" + listen + " state=" + state);
        tile.setState(state);
        tile.setIcon(Icon.createWithResource(this, iconFor(listen)));
        tile.updateTile();
    }

    private static int iconFor(int listen) {
        if (listen == OneMoreProtocol.LISTEN_TRANSPARENT) return R.drawable.ic_tile_transparent;
        if (listen == OneMoreProtocol.LISTEN_OFF) return R.drawable.ic_tile_off;
        return R.drawable.ic_tile_anc;
    }

    private static String listenName(int mode) {
        if (mode == OneMoreProtocol.LISTEN_ANC) return "降噪";
        if (mode == OneMoreProtocol.LISTEN_TRANSPARENT) return "通透";
        if (mode == OneMoreProtocol.LISTEN_OFF) return "关闭";
        return "降噪";
    }
}
