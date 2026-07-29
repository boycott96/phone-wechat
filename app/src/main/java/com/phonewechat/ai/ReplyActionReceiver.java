package com.phonewechat.ai;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.widget.Toast;

public class ReplyActionReceiver extends BroadcastReceiver {
    static final String ACTION_SEND = "com.phonewechat.ai.SEND";
    static final String ACTION_COPY = "com.phonewechat.ai.COPY";
    static final String EXTRA_CONVERSATION = "conversation";
    static final String EXTRA_REPLY = "reply";
    static final String EXTRA_CONTENT_INTENT = "content_intent";
    static final String EXTRA_REMOTE_INTENT = "remote_intent";
    static final String EXTRA_RESULT_KEY = "result_key";

    @Override
    public void onReceive(Context context, Intent intent) {
        String reply = intent.getStringExtra(EXTRA_REPLY);
        String conversation = intent.getStringExtra(EXTRA_CONVERSATION);
        if (reply == null || conversation == null) return;

        if (ACTION_COPY.equals(intent.getAction())) {
            ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText("AI 回复", reply));
            Toast.makeText(context, "回复已复制", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ACTION_SEND.equals(intent.getAction())) return;

        PendingIntent remoteIntent = getPendingIntent(intent, EXTRA_REMOTE_INTENT);
        String resultKey = intent.getStringExtra(EXTRA_RESULT_KEY);
        if (ReplySender.sendRemoteInput(context, remoteIntent, resultKey, reply)) {
            ReplyNotifier.showSent(context, conversation, reply, true);
            return;
        }

        PendingIntent contentIntent = getPendingIntent(intent, EXTRA_CONTENT_INTENT);
        if (contentIntent != null && AutomationCoordinator.start(
                context, conversation, reply, contentIntent)) return;
        ReplyNotifier.showError(context, "无法自动发送",
                "请确认屏幕已解锁并已开启无障碍自动回复权限，或复制后手动发送：" + reply);
    }

    private PendingIntent getPendingIntent(Intent intent, String name) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(name, PendingIntent.class);
        }
        //noinspection deprecation
        return intent.getParcelableExtra(name);
    }
}
