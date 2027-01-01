package com.doubao.sonoflow.app;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.RemoteViews;

import org.json.JSONObject;

/** 桌面小组件基类：2×1 迷你卡片，只显示电量与降噪 / 通透 / 关闭三档。 */
public class SonoWidgetProvider extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        if (appWidgetIds == null) return;
        for (int id : appWidgetIds) {
            render(context, appWidgetManager, id);
        }
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager appWidgetManager,
                                          int appWidgetId, Bundle newOptions) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions);
        render(context, appWidgetManager, appWidgetId);
    }

    static void updateAll(Context context) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(context);
        if (mgr == null) return;
        int[] mini = mgr.getAppWidgetIds(new ComponentName(context, SonoWidgetMiniProvider.class));
        if (mini != null) {
            for (int id : mini) render(context, mgr, id);
        }
    }

    private static void render(Context context, AppWidgetManager mgr, int widgetId) {
        if (mgr == null) return;
        JSONObject s = SonoStateCache.load(context);
        boolean connected = s.optBoolean("connected", false);
        boolean connecting = s.optBoolean("connecting", false);
        int battery = s.optInt("battery", -1);
        int listen = s.optInt("listenMode", -1);

        // 颜色走 values / values-night 资源，卡片随系统明暗切换薯条红金或暖奶油主题
        int colorText = context.getColor(R.color.widget_text);
        int colorDim = context.getColor(R.color.widget_text_dim);
        int colorModel = context.getColor(R.color.widget_model);
        int colorActiveText = context.getColor(R.color.widget_active_text);

        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_sono_mini);
        String model = s.optString("model", "");
        if (model.isEmpty()) model = connected ? "耳机" : "耳机控制";
        views.setTextViewText(R.id.widget_model, model);
        views.setTextViewText(R.id.widget_battery, battery >= 0 ? battery + "%" : "--%");
        views.setTextColor(R.id.widget_battery, connected && battery >= 0 ? colorText : colorDim);
        views.setTextColor(R.id.widget_model, connected ? colorModel : colorDim);

        int listenText = (connected || connecting) ? colorText : colorDim;
        bindListenButton(views, R.id.widget_anc, OneMoreProtocol.LISTEN_ANC, connected,
                listen, listenText, colorActiveText, context, widgetId, 0);
        bindListenButton(views, R.id.widget_transparent, OneMoreProtocol.LISTEN_TRANSPARENT, connected,
                listen, listenText, colorActiveText, context, widgetId, 1);
        bindListenButton(views, R.id.widget_off, OneMoreProtocol.LISTEN_OFF, connected,
                listen, listenText, colorActiveText, context, widgetId, 2);

        views.setOnClickPendingIntent(R.id.widget_root,
                SonoService.openAppIntent(context, widgetId * 16 + 9));
        try {
            mgr.updateAppWidget(widgetId, views);
        } catch (Exception ignored) {
        }
    }

    private static void bindListenButton(RemoteViews views, int viewId, int mode, boolean connected,
                                         int currentListen, int defaultTextColor, int activeTextColor,
                                         Context context, int widgetId, int slot) {
        boolean active = connected && currentListen == mode;
        views.setInt(viewId, "setBackgroundResource",
                active ? R.drawable.widget_pill_active : R.drawable.widget_pill);
        views.setTextColor(viewId, active ? activeTextColor : defaultTextColor);
        Intent i = new Intent(context, SonoService.class)
                .setAction(SonoService.ACTION_SET_LISTEN)
                .putExtra(SonoService.EXTRA_MODE, mode);
        views.setOnClickPendingIntent(viewId, SonoService.pendingIntent(context, i, widgetId * 16 + slot));
    }
}