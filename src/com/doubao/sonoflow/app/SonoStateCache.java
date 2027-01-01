package com.doubao.sonoflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

/** 小组件/磁贴/通知共享的轻量状态快照（由前台服务在状态变化时写入）。 */
final class SonoStateCache {
    private static final String PREFS = "sonoflow_widget_state";

    private SonoStateCache() {
    }

    static void save(Context context, JSONObject state) {
        SharedPreferences.Editor e = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putBoolean("connected", state.optBoolean("connected", false));
        e.putBoolean("connecting", state.optBoolean("connecting", false));
        e.putInt("battery", state.optInt("battery", -1));
        e.putInt("listenMode", state.optInt("listenMode", -1));
        e.putInt("connectionMode", state.optInt("connectionMode", -1));
        e.putInt("spatial", state.optInt("spatial", -1));
        e.putInt("spatialMode", state.optInt("spatialMode", -1));
        e.putInt("hiRes", state.optInt("hiRes", -1));
        e.putInt("gameMode", state.optInt("gameMode", -1));
        e.putString("lastError", state.optString("lastError", ""));
        e.putString("deviceName", state.optString("deviceName", ""));
        e.putString("model", state.optString("model", ""));
        e.putString("platform", state.optString("platform", "onemore"));
        JSONObject features = state.optJSONObject("features");
        e.putString("features", features == null ? "" : features.toString());
        e.apply();
    }

    static JSONObject load(Context context) {
        SharedPreferences p = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONObject o = new JSONObject();
        try {
            o.put("connected", p.getBoolean("connected", false));
            o.put("connecting", p.getBoolean("connecting", false));
            o.put("battery", p.getInt("battery", -1));
            o.put("listenMode", p.getInt("listenMode", -1));
            o.put("connectionMode", p.getInt("connectionMode", -1));
            o.put("spatial", p.getInt("spatial", -1));
            o.put("spatialMode", p.getInt("spatialMode", -1));
            o.put("hiRes", p.getInt("hiRes", -1));
            o.put("gameMode", p.getInt("gameMode", -1));
            o.put("lastError", p.getString("lastError", ""));
            o.put("deviceName", p.getString("deviceName", ""));
            o.put("model", p.getString("model", ""));
            o.put("platform", p.getString("platform", "onemore"));
            String features = p.getString("features", "");
            if (!features.isEmpty()) {
                try {
                    o.put("features", new JSONObject(features));
                } catch (JSONException ignored) {
                }
            }
        } catch (JSONException ignored) {
        }
        return o;
    }
}
