package com.gokularun.atlas.wechat

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.gokularun.atlas.AtlasApp
import com.gokularun.atlas.R
import com.gokularun.atlas.enterForeground
import com.gokularun.atlas.i18n.tr
import com.gokularun.atlas.settings.FeatureFlags
import com.gokularun.atlas.task.TaskService

/** 只保活微信长轮询；任务执行仍由 TaskService 管理。 */
class WechatService : Service() {
    private val runtime get() = (application as AtlasApp).wechat

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TaskService.ensureChannels(this)
        if (intent?.action == ACTION_TURN_OFF && !FeatureFlags.get(this).quitRequested()) runtime.setEnabled(false)
        val foreground = enterForeground(
            NOTIFICATION_ID,
            onFailure = { Log.w("AtlasWechat", "WeChat service could not enter the foreground", it) },
        ) { notification() }
        if (!foreground || FeatureFlags.get(this).quitRequested() || !runtime.sync()) {
            runtime.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runtime.stop()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val off = PendingIntent.getService(this, 1, Intent(this, WechatService::class.java).setAction(ACTION_TURN_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, TaskService.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr(R.string.wechat_notif_title))
            .setContentText(tr(R.string.wechat_notif_body))
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(TaskService.openApp(this))
            .addAction(Notification.Action.Builder(null, tr(R.string.wechat_turn_off), off).build())
            .build()
    }

    companion object {
        const val ACTION_TURN_OFF = "com.gokularun.atlas.wechat.TURN_OFF"
        /** 和 [com.gokularun.atlas.mcp.McpService](30_001)、[com.gokularun.atlas.settings.ChatGptSignInService](30_002)的前台通知错开:它们可能同时开着。 */
        internal const val NOTIFICATION_ID = 30_003
    }
}
