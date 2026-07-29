package com.phonewechat.ai;

import android.app.PendingIntent;

final class RemoteReply {
    final PendingIntent pendingIntent;
    final String resultKey;

    RemoteReply(PendingIntent pendingIntent, String resultKey) {
        this.pendingIntent = pendingIntent;
        this.resultKey = resultKey;
    }
}
