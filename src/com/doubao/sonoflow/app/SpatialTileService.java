package com.doubao.sonoflow.app;

import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;

import org.json.JSONObject;

/** 快捷设置磁贴：开关空间音效。 */
public class SpatialTileService extends TileService {
    private static final String TAG = "SonoFlowS";

    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) return;
        JSONObject s = SonoStateCache.load(this);
        boolean connected = s.optBoolean("connected", false);
        boolean connecting = s.optBoolean("connecting", false);
        int spatial = s.optInt("spatial", -1);
        int conn = s.optInt("connectionMode", -1);
        int state = connected && spatial == 1 ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE;
        Log.i(TAG, "SpatialTile onStartListening connected=" + connected + " connecting=" + connecting
                + " spatial=" + spatial + " conn=" + conn + " state=" + state);
        tile.setLabel("空间音效");
        String sub;
        if (connected) {
            sub = "SonoFlow · " + (spatial == 1 ? "开" : (spatial == 0 ? "关" : "读取中"));
            if (conn == OneMoreProtocol.CONN_LDAC) sub += "（LDAC 开）";
        } else if (connecting) {
            sub = "SonoFlow · 连接中";
        } else {
            sub = "SonoFlow · 未连接";
        }
        if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(sub);
        tile.setState(state);
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_tile_spatial));
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        JSONObject s = SonoStateCache.load(this);
        boolean target = s.optInt("spatial", -1) != 1;
        Log.i(TAG, "SpatialTile onClick spatial=" + s.optInt("spatial", -1) + " target=" + target);
        Tile tile = getQsTile();
        if (tile != null && s.optBoolean("connected", false)) {
            // 部分 ROM 在面板展开时不回调 onStartListening，先按目标状态刷新一次，等耳机 ack 后以真实回读为准
            tile.setState(target ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setIcon(Icon.createWithResource(this, R.drawable.ic_tile_spatial));
            tile.updateTile();
        }
        Intent i = new Intent(this, SonoService.class)
                .setAction(SonoService.ACTION_SET_SPATIAL)
                .putExtra(SonoService.EXTRA_ON, target);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }
}