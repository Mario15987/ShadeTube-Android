package app.shadetube.android.ui.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import app.shadetube.android.MainActivity
import app.shadetube.android.R
import app.shadetube.android.ShadeTubeApp
import app.shadetube.android.playback.PlaybackUiState
import app.shadetube.android.playback.ShadeTubePlaybackService

class ShadeTubeWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val state = (context.applicationContext as? ShadeTubeApp)
            ?.container
            ?.playbackController
            ?.uiState
            ?.value
            ?: PlaybackUiState()
        for (widgetId in appWidgetIds) {
            appWidgetManager.updateAppWidget(widgetId, buildRemoteViews(context, state))
        }
    }

    companion object {
        fun requestUpdate(context: Context, state: PlaybackUiState) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(ComponentName(context, ShadeTubeWidgetProvider::class.java))
                if (ids.isEmpty()) return
                val views = buildRemoteViews(context, state)
                for (id in ids) {
                    mgr.updateAppWidget(id, views)
                }
            }
        }

        private fun buildRemoteViews(context: Context, state: PlaybackUiState): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_shadetube_media)
            val track = state.currentTrack
            views.setTextViewText(
                R.id.widget_title,
                track?.name ?: context.getString(R.string.app_name),
            )
            views.setTextViewText(
                R.id.widget_subtitle,
                track?.artistLine ?: context.getString(R.string.nothing_here),
            )
            views.setImageViewResource(
                R.id.widget_play_pause,
                if (state.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            )

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ShadeTubePlaybackService.EXTRA_OPEN_NOW_PLAYING, track != null)
            }
            val openPending = PendingIntent.getActivity(
                context,
                100,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPending)
            views.setOnClickPendingIntent(
                R.id.widget_prev,
                servicePendingIntent(context, 101, ShadeTubePlaybackService.ACTION_WIDGET_PREV),
            )
            views.setOnClickPendingIntent(
                R.id.widget_play_pause,
                servicePendingIntent(context, 102, ShadeTubePlaybackService.ACTION_WIDGET_PLAY_PAUSE),
            )
            views.setOnClickPendingIntent(
                R.id.widget_next,
                servicePendingIntent(context, 103, ShadeTubePlaybackService.ACTION_WIDGET_NEXT),
            )
            return views
        }

        private fun servicePendingIntent(context: Context, reqCode: Int, action: String): PendingIntent {
            val intent = Intent(context, ShadeTubePlaybackService::class.java).setAction(action)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context,
                    reqCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } else {
                PendingIntent.getService(
                    context,
                    reqCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        }
    }
}
