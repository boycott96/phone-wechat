package com.phonewechat.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 诊断日志：写入本机偏好设置，供主界面查看。
 * 不再弹系统通知——联调时刷通知栏只会干扰，真正有用的是 App 内可滚动的时间线。
 */
final class Diagnostics {
    private static final String FILE = "diagnostics_log";
    private static final String KEY_ENTRIES = "entries";
    private static final int MAX_ENTRIES = 80;
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA);

    private static final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());

    interface Listener {
        void onDiagnosticsUpdated();
    }

    private Diagnostics() {}

    static boolean isEnabled(Context context) {
        return AppPreferences.isDiagnostics(context);
    }

    static void addListener(Listener listener) {
        if (listener != null) listeners.add(listener);
    }

    static void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    static void log(Context context, String title, String details) {
        if (!isEnabled(context)) return;
        Context app = context.getApplicationContext();
        long now = System.currentTimeMillis();
        String line = TIME.format(new Date(now)) + "  " + title
                + (details == null || details.isEmpty() ? "" : "\n" + details);

        SharedPreferences prefs = app.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        List<String> entries = loadRaw(prefs);
        entries.add(0, line);
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(entries.size() - 1);
        }
        saveRaw(prefs, entries);
        notifyListeners();
    }

    /** 诊断开启时始终记一笔；关闭时忽略。用于无障碍每一步的轨迹。 */
    static void step(Context context, String title, String details) {
        log(context, title, details);
    }

    static String readAll(Context context) {
        List<String> entries = loadRaw(
                context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE));
        if (entries.isEmpty()) {
            return "暂无诊断日志。\n打开上方「诊断模式」并保存后，收到微信消息或触发自动发送时会写到这里。";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) sb.append("\n\n────────\n\n");
            sb.append(entries.get(i));
        }
        return sb.toString();
    }

    static void clear(Context context) {
        context.getApplicationContext()
                .getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ENTRIES)
                .apply();
        notifyListeners();
    }

    /** 描述一条通知的解析结果，用于核对群聊判定、时间戳、过滤规则是否符合预期。 */
    static String describe(WeChatMessage message, String verdict) {
        return "会话：" + message.conversation
                + "\n正文：" + message.text
                + "\n时间戳：" + message.timestamp
                + "\n历史条数：" + message.history.size()
                + "\n群聊：" + message.group + "　疑似群聊：" + message.maybeGroup
                + "\n可用：" + message.isUsable()
                + "\n判定：" + verdict;
    }

    private static List<String> loadRaw(SharedPreferences prefs) {
        List<String> out = new ArrayList<>();
        String raw = prefs.getString(KEY_ENTRIES, "[]");
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj != null) {
                    String text = obj.optString("text", "");
                    if (!text.isEmpty()) out.add(text);
                } else {
                    String text = array.optString(i, "");
                    if (!text.isEmpty()) out.add(text);
                }
            }
        } catch (JSONException ignored) {
            // 损坏时当空日志。
        }
        return out;
    }

    private static void saveRaw(SharedPreferences prefs, List<String> entries) {
        JSONArray array = new JSONArray();
        for (String entry : entries) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("text", entry);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(obj);
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply();
    }

    private static void notifyListeners() {
        main.post(() -> {
            for (Listener listener : listeners) {
                try {
                    listener.onDiagnosticsUpdated();
                } catch (RuntimeException ignored) {
                    // 界面已销毁时忽略。
                }
            }
        });
    }
}
