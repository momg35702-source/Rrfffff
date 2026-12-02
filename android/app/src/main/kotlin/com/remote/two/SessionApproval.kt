package com.remote.two

import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

/** Local approval gate. Backend must independently verify owner, requester, expiry and one-time session token. */
object SessionApproval {
    fun notifyIncoming(context: Context, requesterLabel: String, sessionId: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel("remote_two_requests", "Connection requests", NotificationManager.IMPORTANCE_HIGH))
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pending = open?.let { PendingIntent.getActivity(context, sessionId.hashCode(), it,
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0) }
        val notification = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, "remote_two_requests") else Notification.Builder(context)
        notification.setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Remote Two connection request")
            .setContentText("$requesterLabel is requesting access. Open the app to review and approve.")
            .setAutoCancel(true)
        if (pending != null) notification.setContentIntent(pending)
        manager.notify(sessionId.hashCode(), notification.build())
    }
}
