package com.phonewechat.ai;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

final class ReplyNotifier {
    private static final String CHANNEL_REPLIES = "ai_replies";
    private static final String CHANNEL_STATUS = "reply_status";

    private ReplyNotifier() {}

    static void createChannel(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel replies = new NotificationChannel(
                CHANNEL_REPLIES, "AI 回复建议", NotificationManager.IMPORTANCE_HIGH);
        replies.setDescription("显示收到的微信消息及生成的回复");
        NotificationChannel status = new NotificationChannel(
                CHANNEL_STATUS, "回复状态", NotificationManager.IMPORTANCE_DEFAULT);
        manager.createNotificationChannel(replies);
        manager.createNotificationChannel(status);
    }

    static void showSuggestion(Context context, String conversation, String reply, String reason,
                               PendingIntent contentIntent, RemoteReply remoteReply) {
        createChannel(context);
        int id = notificationId(conversation);
        Intent sendIntent = actionIntent(context, ReplyActionReceiver.ACTION_SEND,
                conversation, reply, contentIntent, remoteReply);
        Intent copyIntent = actionIntent(context, ReplyActionReceiver.ACTION_COPY,
                conversation, reply, contentIntent, remoteReply);
        PendingIntent send = PendingIntent.getBroadcast(context, id * 10 + 1, sendIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent copy = PendingIntent.getBroadcast(context, id * 10 + 2, copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String body = reason == null || reason.isEmpty()
                ? reply : reply + "\n\n未自动发送：" + reason;
        Notification.Builder builder = new Notification.Builder(context, CHANNEL_REPLIES)
                .setSmallIcon(R.drawable.ic_app)
                .setContentTitle(conversation + " · AI 回复建议")
                .setContentText(reply)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .addAction(new Notification.Action.Builder(null, "发送", send).build())
                .addAction(new Notification.Action.Builder(null, "复制", copy).build());
        if (contentIntent != null) builder.setContentIntent(contentIntent);
        context.getSystemService(NotificationManager.class).notify(id, builder.build());
    }

    static void showSent(Context context, String conversation, String reply, boolean confirmed) {
        createChannel(context);
        Notification notification = new Notification.Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_app)
                .setContentTitle((confirmed ? "已回复 " : "已发送（未能确认结果）") + conversation)
                .setContentText(reply)
                .setStyle(new Notification.BigTextStyle().bigText(reply))
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
        context.getSystemService(NotificationManager.class)
                .notify(notificationId(conversation), notification);
    }

    static void showError(Context context, String title, String details) {
        createChannel(context);
        Notification notification = new Notification.Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_app)
                .setContentTitle(title)
                .setContentText(details)
                .setStyle(new Notification.BigTextStyle().bigText(details))
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
        context.getSystemService(NotificationManager.class)
                .notify((int) (System.currentTimeMillis() & 0x7fffffff), notification);
    }

    private static Intent actionIntent(Context context, String action, String conversation,
                                       String reply, PendingIntent contentIntent,
                                       RemoteReply remoteReply) {
        Intent intent = new Intent(context, ReplyActionReceiver.class);
        intent.setAction(action);
        // PendingIntent 的相等性不看 extras，只看 action/data/type/class。
        // 会话名放进 data，两个会话的 requestCode 万一撞号也不会互相覆盖，把回复发错人。
        intent.setData(Uri.fromParts("wechatai", conversation, action));
        intent.putExtra(ReplyActionReceiver.EXTRA_CONVERSATION, conversation);
        intent.putExtra(ReplyActionReceiver.EXTRA_REPLY, reply);
        intent.putExtra(ReplyActionReceiver.EXTRA_CONTENT_INTENT, contentIntent);
        if (remoteReply != null) {
            intent.putExtra(ReplyActionReceiver.EXTRA_REMOTE_INTENT, remoteReply.pendingIntent);
            intent.putExtra(ReplyActionReceiver.EXTRA_RESULT_KEY, remoteReply.resultKey);
        }
        return intent;
    }

    /** 留出低位空间给 PendingIntent 的 requestCode（id * 10 + n），避免 int 溢出后互相撞号。 */
    private static int notificationId(String conversation) {
        return 10_000 + (conversation.hashCode() & 0x00ffffff);
    }
}
