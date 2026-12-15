package com.djdeozz.mkmusic

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class MusicWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        try {
            for (id in ids) updateWidget(context, manager, id)
        } catch (e: Exception) {
            // Un fallo del widget no debe afectar a la app.
        }
    }

    companion object {
        fun updateAll(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, MusicWidget::class.java))
                for (id in ids) updateWidget(context, manager, id)
            } catch (e: Exception) {
                // Sin widgets instalados: nada que hacer.
            }
        }

        private fun updateWidget(context: Context, manager: AppWidgetManager, id: Int) {
            val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            val views = RemoteViews(context.packageName, R.layout.widget_layout)
            views.setTextViewText(R.id.widgetTitle, prefs.getString(Prefs.WIDGET_TITLE, "MkMusic"))
            views.setTextViewText(R.id.widgetArtist, prefs.getString(Prefs.WIDGET_ARTIST, "Toca para abrir"))
            val playing = prefs.getBoolean(Prefs.WIDGET_PLAYING, false)
            views.setImageViewResource(
                R.id.widgetPlay,
                if (playing) R.drawable.ic_pause else R.drawable.ic_play
            )

            val openIntent = Intent(context, MainActivity::class.java)
            views.setOnClickPendingIntent(
                R.id.widgetTitle,
                PendingIntent.getActivity(
                    context, 0, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            views.setOnClickPendingIntent(R.id.widgetPlay, serviceIntent(context, PlaybackService.ACTION_TOGGLE, 1))
            views.setOnClickPendingIntent(R.id.widgetNext, serviceIntent(context, PlaybackService.ACTION_NEXT, 2))
            views.setOnClickPendingIntent(R.id.widgetPrev, serviceIntent(context, PlaybackService.ACTION_PREV, 3))
            manager.updateAppWidget(id, views)
        }

        private fun serviceIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, PlaybackService::class.java).setAction(action)
            return PendingIntent.getService(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
