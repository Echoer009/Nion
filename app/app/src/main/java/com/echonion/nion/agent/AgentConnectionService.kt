package com.echonion.nion.agent

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.echonion.nion.MainActivity
import com.echonion.nion.R

/**
 * Agent 连接的前台服务 —— 只要还有 Worker 在跑，就让进程活着、WebSocket 不断。
 *
 * 启停由 [AgentHub] 决定（存在 STARTING/RUNNING/WAITING 的 Worker 时启动，全部空闲后停止），
 * 本类只负责前台通知文案和进程优先级，不持有任何连接状态。
 */
class AgentConnectionService : Service() {

    /**
     * 收到启动/更新请求：先挂前台通知（startForegroundService 要求 5 秒内调用），
     * 再根据活动 Worker 数决定是常驻还是立刻停掉。
     *
     * @param intent 携带活动 Worker 数（系统粘性重启时为 null）
     * @param flags 启动标志
     * @param startId 本次启动的 id
     * @return 粘性重启策略
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // intent 为 null 表示系统把进程拉起来重启服务，此时 Worker 数未知，先按 1 显示，
        // AgentHub 加载完本地库后会再次 sync 修正（没有 Worker 就立即 stopSelf）
        val active = intent?.getIntExtra(EXTRA_ACTIVE_WORKERS, -1)?.takeIf { it >= 0 } ?: 1
        startForeground(NOTIFICATION_ID, buildNotification(active))
        if (active <= 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /**
     * 不提供绑定。
     *
     * @param intent 绑定请求
     * @return 始终 null
     */
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 构造前台通知：标题固定，正文显示运行中的 Worker 数。
     *
     * @param active 活动 Worker 数
     * @return 前台通知
     */
    private fun buildNotification(active: Int) = NotificationCompat.Builder(this, AgentNotifications.CHANNEL_SERVICE)
        .setSmallIcon(R.drawable.ic_launcher)
        .setContentTitle("Nion Agent")
        .setContentText("$active 个 Worker 运行中")
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setContentIntent(
            android.app.PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_OPEN_AGENT, true)
                },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .build()

    companion object {

        /** Intent 里活动 Worker 数的 key */
        private const val EXTRA_ACTIVE_WORKERS = "active_workers"

        /** 前台通知 id（固定，重复启动覆盖同一条） */
        private const val NOTIFICATION_ID = 0x4147

        /**
         * 按活动 Worker 数同步服务状态：>0 启动/更新，0 停止。
         *
         * @param context 任意 Context
         * @param activeWorkers 当前处于 STARTING/RUNNING/WAITING 的 Worker 数
         */
        fun sync(context: Context, activeWorkers: Int) {
            val intent = Intent(context, AgentConnectionService::class.java)
                .putExtra(EXTRA_ACTIVE_WORKERS, activeWorkers)
            if (activeWorkers > 0) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.stopService(intent)
            }
        }
    }
}
