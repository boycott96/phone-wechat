package com.phonewechat.ai;

import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

final class ReplySender {
    private ReplySender() {}

    static boolean sendRemoteInput(Context context, PendingIntent pendingIntent,
                                   String resultKey, String reply) {
        if (pendingIntent == null || resultKey == null || resultKey.isEmpty()) return false;
        try {
            Intent fillIn = new Intent();
            Bundle results = new Bundle();
            results.putCharSequence(resultKey, reply);
            RemoteInput input = new RemoteInput.Builder(resultKey).build();
            RemoteInput.addResultsToIntent(new RemoteInput[]{input}, fillIn, results);
            pendingIntent.send(context, 0, fillIn);
            return true;
        } catch (PendingIntent.CanceledException ignored) {
            return false;
        }
    }
}
