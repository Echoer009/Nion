package com.echonion.nion.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.echonion.nion.MainActivity
import com.echonion.nion.R

/**
 * Super Agent 的系统通知 —— 两条渠道：
 * - 「Agent 待你拍板」：Worker 请求权限，高优先级，点通知打开 App；
 * - 「Agent 连接」：前台服务的常驻通知，低优先级不打扰。
 */
object AgentNotifications {

    /** 权限请求通知渠道（IMPORTANCE_HIGH，会响铃/横幅） */
    const val CHANNEL_PERMISSION = "agent_permission"

    /** 前台服务常驻通知渠道（IMPORTANCE_LOW，无声音） */
    const val CHANNEL_SERVICE = "agent_service"

    /**
     * 创建两条通知渠道。重复调用安全（系统忽略已存在的渠道）。
     *
     * @param context 任意 Context
     */
    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PERMISSION,
                "Agent 待你拍板",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "电脑上的 Agent 需要你回答才能继续"
                enableVibration(true)
                setShowBadge(true)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SERVICE,
                "Agent 连接",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "有 Worker 运行时保持与 relay 的连接"
                setShowBadge(false)
                setSound(null, null)
            },
        )
    }

    /**
     * 弹出一条权限请求通知。
     *
     * @param context 任意 Context
     * @param permission 待拍板的权限请求
     */
    fun showPermission(context: Context, permission: PendingPermission) {
        val body = permission.detail?.takeIf { it.isNotBlank() } ?: "点开回答后 Agent 继续跑"
        val notification = NotificationCompat.Builder(context, CHANNEL_PERMISSION)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(permission.title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, permissionId(permission.workerId, permission.requestId)))
            .build()
        manager(context).notify(permissionId(permission.workerId, permission.requestId), notification)
    }

    /**
     * 撤掉一条权限请求通知（Worker 已回答或请求被取消）。
     *
     * @param context 任意 Context
     * @param workerId Worker id
     * @param requestId 权限请求 id
     */
    fun cancelPermission(context: Context, workerId: String, requestId: String) {
        manager(context).cancel(permissionId(workerId, requestId))
    }

    /**
     * 弹出一条「等你回答」通知 —— 电脑上的 Worker 通过 `worker.ask` 向用户提问时用。
     *
     * 和权限请求同一渠道、同一风格；标题是第一道题，正文固定「等你回答」。
     *
     * @param context 任意 Context
     * @param ask 待回答的提问
     */
    fun showAsk(context: Context, ask: PendingAsk) {
        val title = ask.questions.firstOrNull()?.question?.takeIf { it.isNotBlank() } ?: "Agent 有问题"
        val body = if (ask.questions.size > 1) "等你回答（共 ${ask.questions.size} 题）" else "等你回答"
        val notification = NotificationCompat.Builder(context, CHANNEL_PERMISSION)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, askId(ask.workerId, ask.requestId)))
            .build()
        manager(context).notify(askId(ask.workerId, ask.requestId), notification)
    }

    /**
     * 撤掉一条「等你回答」通知（已答、被取消或 Worker 结束）。
     *
     * @param context 任意 Context
     * @param workerId Worker id
     * @param requestId 提问 id
     */
    fun cancelAsk(context: Context, workerId: String, requestId: String) {
        manager(context).cancel(askId(workerId, requestId))
    }

    /**
     * 弹出一条设备间请求 / 设置修改的审批通知（协议 §7.6）。
     *
     * 和权限请求同一渠道、同一风格：标题是一句话说明，正文是命令原文、路径等详情。
     *
     * @param context 任意 Context
     * @param approval 待拍板的设备间请求
     */
    fun showMeshApproval(context: Context, approval: MeshApproval) {
        val body = approval.detail?.takeIf { it.isNotBlank() } ?: "点开选择允许或拒绝"
        val notification = NotificationCompat.Builder(context, CHANNEL_PERMISSION)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(approval.title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, meshId(approval.id)))
            .build()
        manager(context).notify(meshId(approval.id), notification)
    }

    /**
     * 撤掉一条设备间审批通知（已拍板、涉及设备被删除或换服务器）。
     *
     * @param context 任意 Context
     * @param approvalId 审批 id
     */
    fun cancelMeshApproval(context: Context, approvalId: String) {
        manager(context).cancel(meshId(approvalId))
    }

    /**
     * 构造"点通知打开 App"的 PendingIntent，点击后 App 直接进 Agent 页。
     *
     * @param context 任意 Context
     * @param requestCode PendingIntent 区分码
     * @return 可挂到通知上的 PendingIntent
     */
    fun openAppIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            // UI 层据此直接打开 Agent 页
            putExtra(EXTRA_OPEN_AGENT, true)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * 权限请求通知的稳定 id —— 同一个 (worker, request) 始终一条通知。
     *
     * @param workerId Worker id
     * @param requestId 权限请求 id
     * @return 通知 id
     */
    private fun permissionId(workerId: String, requestId: String): Int =
        ("agent_permission/$workerId/$requestId").hashCode() and 0x7FFFFFFF

    /**
     * 提问通知的稳定 id —— 同一个 (worker, request) 始终一条通知。
     *
     * @param workerId Worker id
     * @param requestId 提问 id
     * @return 通知 id
     */
    private fun askId(workerId: String, requestId: String): Int =
        ("agent_ask/$workerId/$requestId").hashCode() and 0x7FFFFFFF

    /**
     * 设备间审批通知的稳定 id —— 同一个审批始终一条通知。
     *
     * @param approvalId 审批 id
     * @return 通知 id
     */
    private fun meshId(approvalId: String): Int =
        ("agent_mesh/$approvalId").hashCode() and 0x7FFFFFFF

    /**
     * 取通知管理器。
     *
     * @param context 任意 Context
     * @return 系统通知管理器
     */
    private fun manager(context: Context): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}

/**
 * 「点通知打开 Agent 页」的 Intent extra key，UI 层读取后直接跳 Agent 页。
 */
const val EXTRA_OPEN_AGENT = "open_agent"
