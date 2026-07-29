package com.phonewechat.ai;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

final class AppPreferences {
    private static final String FILE = "settings";
    private static final String COOLDOWN_PREFIX = "cooldown:";
    static final String DEFAULT_URL = "https://api.openai.com/v1/chat/completions";
    static final String DEFAULT_MODEL = "gpt-4.1-mini";
    static final float DEFAULT_TEMPERATURE = 0.6f;
    static final int DEFAULT_MAX_TOKENS = 300;
    static final float MIN_TEMPERATURE = 0f;
    static final float MAX_TEMPERATURE = 2f;
    static final int MIN_MAX_TOKENS = 50;
    static final int MAX_MAX_TOKENS = 2000;
    static final int DEFAULT_DELAY_SECONDS = 20;
    static final int MAX_DELAY_SECONDS = 300;
    static final int DEFAULT_COOLDOWN_MINUTES = 5;
    static final int MAX_COOLDOWN_MINUTES = 120;
    private static final String DEFAULT_PROMPT = "你正在替我回复私人微信消息。请自然、简短地回复，不要提及你是 AI，不要编造事实；涉及转账、验证码、账号安全、承诺或不确定信息时，明确建议我本人处理。只输出要发送的回复正文。";

    /** 一次性携带全部设置，避免每加一个参数就改一次 save() 的签名。 */
    static final class Settings {
        boolean enabled;
        boolean autoSend;
        boolean diagnostics;
        /** 关掉后不再因转账、验证码等词退回人工，全自动但风险自负。 */
        boolean blockSensitive = true;
        /** 关掉后不再校验聊天页标题，只要有底部输入框就发——可能发错会话。 */
        boolean strictChatCheck = true;
        String apiUrl = DEFAULT_URL;
        String apiKey = "";
        String model = DEFAULT_MODEL;
        String systemPrompt = DEFAULT_PROMPT;
        /** 留空表示对所有私聊自动发送；填了就只对名单内的人生效。 */
        String allowlist = "";
        float temperature = DEFAULT_TEMPERATURE;
        int maxTokens = DEFAULT_MAX_TOKENS;
        /** 0 表示收到就发，不留人工介入的时间。 */
        int delaySeconds = DEFAULT_DELAY_SECONDS;
        /** 0 表示不限制同一会话的自动回复频率。 */
        int cooldownMinutes = DEFAULT_COOLDOWN_MINUTES;
    }

    private AppPreferences() {}

    static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static Settings load(Context context) {
        SharedPreferences prefs = prefs(context);
        Settings settings = new Settings();
        settings.enabled = prefs.getBoolean("enabled", false);
        settings.autoSend = prefs.getBoolean("auto_send", false);
        settings.diagnostics = prefs.getBoolean("diagnostics", false);
        settings.blockSensitive = prefs.getBoolean("block_sensitive", true);
        settings.strictChatCheck = prefs.getBoolean("strict_chat_check", true);
        settings.apiUrl = prefs.getString("api_url", DEFAULT_URL);
        settings.apiKey = prefs.getString("api_key", "");
        settings.model = prefs.getString("model", DEFAULT_MODEL);
        settings.systemPrompt = prefs.getString("system_prompt", DEFAULT_PROMPT);
        settings.allowlist = prefs.getString("allowlist", "");
        settings.temperature = clampTemperature(prefs.getFloat("temperature", DEFAULT_TEMPERATURE));
        settings.maxTokens = clampMaxTokens(prefs.getInt("max_tokens", DEFAULT_MAX_TOKENS));
        settings.delaySeconds = clampDelay(prefs.getInt("delay_seconds", DEFAULT_DELAY_SECONDS));
        settings.cooldownMinutes = clampCooldown(
                prefs.getInt("cooldown_minutes", DEFAULT_COOLDOWN_MINUTES));
        return settings;
    }

    static void save(Context context, Settings settings) {
        prefs(context).edit()
                .putBoolean("enabled", settings.enabled)
                .putBoolean("auto_send", settings.autoSend)
                .putBoolean("diagnostics", settings.diagnostics)
                .putBoolean("block_sensitive", settings.blockSensitive)
                .putBoolean("strict_chat_check", settings.strictChatCheck)
                .putString("api_url", settings.apiUrl.trim())
                .putString("api_key", settings.apiKey.trim())
                .putString("model", settings.model.trim())
                .putString("system_prompt", settings.systemPrompt.trim())
                .putString("allowlist", settings.allowlist.trim())
                .putFloat("temperature", clampTemperature(settings.temperature))
                .putInt("max_tokens", clampMaxTokens(settings.maxTokens))
                .putInt("delay_seconds", clampDelay(settings.delaySeconds))
                .putInt("cooldown_minutes", clampCooldown(settings.cooldownMinutes))
                .apply();
    }

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean("enabled", false);
    }

    static boolean isAutoSend(Context context) {
        return prefs(context).getBoolean("auto_send", false);
    }

    static boolean isDiagnostics(Context context) {
        return prefs(context).getBoolean("diagnostics", false);
    }

    static boolean blockSensitive(Context context) {
        return prefs(context).getBoolean("block_sensitive", true);
    }

    static boolean strictChatCheck(Context context) {
        return prefs(context).getBoolean("strict_chat_check", true);
    }

    static long delayMs(Context context) {
        return clampDelay(prefs(context).getInt("delay_seconds", DEFAULT_DELAY_SECONDS)) * 1000L;
    }

    static long cooldownMs(Context context) {
        return clampCooldown(prefs(context).getInt("cooldown_minutes", DEFAULT_COOLDOWN_MINUTES))
                * 60_000L;
    }

    /** 名单留空表示不做限制，对所有私聊都自动发送。 */
    static Set<String> allowlist(Context context) {
        String raw = prefs(context).getString("allowlist", "");
        if (raw.trim().isEmpty()) return Collections.emptySet();
        Set<String> names = new LinkedHashSet<>();
        for (String name : raw.split("[\\n,，;；]")) {
            String trimmed = name.trim();
            if (!trimmed.isEmpty()) names.add(trimmed);
        }
        return names;
    }

    static boolean isAllowed(Context context, String conversation) {
        Set<String> names = allowlist(context);
        return names.isEmpty() || names.contains(conversation);
    }

    /** 名单里明确写了这个名字，视为用户已确认它是私聊，可以覆盖"疑似群聊"的猜测。 */
    static boolean isExplicitlyListed(Context context, String conversation) {
        return allowlist(context).contains(conversation);
    }

    /** 冷却写进偏好设置，服务被系统重启后不会归零导致连发。 */
    static boolean inCooldown(Context context, String conversation, long windowMs) {
        if (windowMs <= 0) return false;
        long last = prefs(context).getLong(COOLDOWN_PREFIX + conversation, 0L);
        return last > 0 && System.currentTimeMillis() - last < windowMs;
    }

    static void noteAutoSend(Context context, String conversation, long windowMs) {
        SharedPreferences prefs = prefs(context);
        SharedPreferences.Editor editor = prefs.edit();
        long now = System.currentTimeMillis();
        editor.putLong(COOLDOWN_PREFIX + conversation, now);
        long keepFor = Math.max(windowMs * 4, 60 * 60_000L);
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (!entry.getKey().startsWith(COOLDOWN_PREFIX)) continue;
            Object value = entry.getValue();
            if (value instanceof Long && now - (Long) value > keepFor) {
                editor.remove(entry.getKey());
            }
        }
        editor.apply();
    }

    static int clampDelay(int seconds) {
        return Math.max(0, Math.min(MAX_DELAY_SECONDS, seconds));
    }

    static int clampCooldown(int minutes) {
        return Math.max(0, Math.min(MAX_COOLDOWN_MINUTES, minutes));
    }

    static float clampTemperature(float value) {
        if (Float.isNaN(value)) return DEFAULT_TEMPERATURE;
        return Math.max(MIN_TEMPERATURE, Math.min(MAX_TEMPERATURE, value));
    }

    static int clampMaxTokens(int value) {
        return Math.max(MIN_MAX_TOKENS, Math.min(MAX_MAX_TOKENS, value));
    }
}
