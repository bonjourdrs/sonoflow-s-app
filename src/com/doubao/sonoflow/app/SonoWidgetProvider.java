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
    private static final int COLOR_TEXT = 0xFF111214;
    private static final int COLOR_DIM = 0xFFC7C7CC;
    private static final int COLOR_MODEL = 0xFF8E8E93;
    private static final int COLOR_WHITE = 0xFFFFFFFF;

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

        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_sono_mini);
        views.setTextViewText(R.id.widget_battery, battery >= 0 ? battery + "%" : "--%");
        views.setTextColor(R.id.widget_battery, connected ? COLOR_TEXT : COLOR_DIM);
        views.setTextColor(R.id.widget_model, connected ? COLOR_MODEL : COLOR_DIM);

        int listenText = (connected || connecting) ? COLOR_TEXT : COLOR_DIM;
        bindListenButton(views, R.id.widget_anc, OneMoreProtocol.LISTEN_ANC, connected, listen, listenText, context, widgetId, 0);
        bindListenButton(views, R.id.widget_transparent, OneMoreProtocol.LISTEN_TRANSPARENT, connected, listen, listenText, context, widgetId, 1);
        bindListenButton(views, R.id.widget_off, OneMoreProtocol.LISTEN_OFF, connected, listen, listenText, context, widgetId, 2);

        views.setOnClickPendingIntent(R.id.widget_root,
                SonoService.openAppIntent(context, widgetId * 16 + 9));
        try {
            mgr.updateAppWidget(widgetId, views);
        } catch (Exception ignored) {
        }
    }

    private static void bindListenButton(RemoteViews views, int viewId, int mode, boolean connected,
                                         int currentListen, int defaultTextColor, Context context,
                                         int widgetId, int slot) {
        boolean active = connected && currentListen == mode;
        views.setInt(viewId, "setBackgroundResource",
                active ? R.drawable.widget_pill_active : R.drawable.widget_pill);
        views.setTextColor(viewId, active ? COLOR_WHITE : defaultTextColor);
        Intent i = new Intent(context, SonoService.class)
                .setAction(SonoService.ACTION_SET_LISTEN)
                .putExtra(SonoService.EXTRA_MODE, mode);
        views.setOnClickPendingIntent(viewId, SonoService.pendingIntent(context, i, widgetId * 16 + slot));
    }
}
