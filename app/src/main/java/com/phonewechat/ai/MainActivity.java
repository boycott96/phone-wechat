package com.phonewechat.ai;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity implements Diagnostics.Listener {
    private TextView notificationStatus;
    private TextView accessibilityStatus;
    private TextView overlayStatus;
    private TextView testResult;
    private TextView diagnosticsLog;
    private EditText apiUrl;
    private EditText apiKey;
    private EditText model;
    private EditText systemPrompt;
    private EditText temperature;
    private EditText maxTokens;
    private EditText allowlist;
    private EditText delaySeconds;
    private EditText cooldownMinutes;
    private Switch enabledSwitch;
    private Switch autoSendSwitch;
    private Switch diagnosticsSwitch;
    private Switch blockSensitiveSwitch;
    private Switch strictChatCheckSwitch;
    private Button testButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        notificationStatus = findViewById(R.id.notificationStatus);
        accessibilityStatus = findViewById(R.id.accessibilityStatus);
        overlayStatus = findViewById(R.id.overlayStatus);
        testResult = findViewById(R.id.testResult);
        diagnosticsLog = findViewById(R.id.diagnosticsLog);
        apiUrl = findViewById(R.id.apiUrl);
        apiKey = findViewById(R.id.apiKey);
        model = findViewById(R.id.model);
        systemPrompt = findViewById(R.id.systemPrompt);
        temperature = findViewById(R.id.temperature);
        maxTokens = findViewById(R.id.maxTokens);
        allowlist = findViewById(R.id.allowlist);
        delaySeconds = findViewById(R.id.delaySeconds);
        cooldownMinutes = findViewById(R.id.cooldownMinutes);
        enabledSwitch = findViewById(R.id.enabledSwitch);
        autoSendSwitch = findViewById(R.id.autoSendSwitch);
        diagnosticsSwitch = findViewById(R.id.diagnosticsSwitch);
        blockSensitiveSwitch = findViewById(R.id.blockSensitiveSwitch);
        strictChatCheckSwitch = findViewById(R.id.strictChatCheckSwitch);
        testButton = findViewById(R.id.testButton);
        Button notificationButton = findViewById(R.id.openNotificationSettings);
        Button accessibilityButton = findViewById(R.id.openAccessibilitySettings);
        Button overlayButton = findViewById(R.id.openOverlaySettings);
        Button saveButton = findViewById(R.id.saveButton);
        Button refreshDiagnostics = findViewById(R.id.refreshDiagnostics);
        Button clearDiagnostics = findViewById(R.id.clearDiagnostics);

        AppPreferences.Settings settings = AppPreferences.load(this);
        apiUrl.setText(settings.apiUrl);
        apiKey.setText(settings.apiKey);
        model.setText(settings.model);
        systemPrompt.setText(settings.systemPrompt);
        temperature.setText(String.valueOf(settings.temperature));
        maxTokens.setText(String.valueOf(settings.maxTokens));
        allowlist.setText(settings.allowlist);
        delaySeconds.setText(String.valueOf(settings.delaySeconds));
        cooldownMinutes.setText(String.valueOf(settings.cooldownMinutes));
        enabledSwitch.setChecked(settings.enabled);
        autoSendSwitch.setChecked(settings.autoSend);
        diagnosticsSwitch.setChecked(settings.diagnostics);
        blockSensitiveSwitch.setChecked(settings.blockSensitive);
        strictChatCheckSwitch.setChecked(settings.strictChatCheck);

        notificationButton.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        accessibilityButton.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        overlayButton.setOnClickListener(v -> openOverlaySettings());
        testButton.setOnClickListener(v -> test());
        saveButton.setOnClickListener(v -> save());
        refreshDiagnostics.setOnClickListener(v -> refreshDiagnosticsLog());
        clearDiagnostics.setOnClickListener(v -> {
            Diagnostics.clear(this);
            refreshDiagnosticsLog();
            Toast.makeText(this, "诊断日志已清空", Toast.LENGTH_SHORT).show();
        });

        ReplyNotifier.createChannel(this);
        requestNotificationPermission();
        refreshDiagnosticsLog();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Diagnostics.addListener(this);
        refreshPermissionStatus();
        refreshDiagnosticsLog();
    }

    @Override
    protected void onPause() {
        Diagnostics.removeListener(this);
        super.onPause();
    }

    @Override
    public void onDiagnosticsUpdated() {
        refreshDiagnosticsLog();
    }

    private void refreshDiagnosticsLog() {
        if (diagnosticsLog != null) {
            diagnosticsLog.setText(Diagnostics.readAll(this));
        }
    }

    /** 用界面上当前填的值试打一次，不必先保存。 */
    private void test() {
        AppPreferences.Settings settings = collect();
        String invalid = AiClient.validate(settings.apiUrl, settings.apiKey, settings.model);
        if (invalid != null) {
            showTestResult(invalid);
            return;
        }
        testButton.setEnabled(false);
        showTestResult(getString(R.string.testing_connection));
        AiClient.test(settings, (ok, message) -> {
            testButton.setEnabled(true);
            showTestResult((ok ? "✓ " : "✗ ") + message);
        });
    }

    private void save() {
        AppPreferences.Settings settings = collect();
        if (settings.enabled) {
            String invalid = AiClient.validate(settings.apiUrl, settings.apiKey, settings.model);
            if (invalid != null) {
                Toast.makeText(this, invalid, Toast.LENGTH_LONG).show();
                return;
            }
            if (settings.systemPrompt.isEmpty()) {
                Toast.makeText(this, "请填写回复风格", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        AppPreferences.save(this, settings);

        if (settings.enabled && !AiClient.looksLikeChatEndpoint(settings.apiUrl)) {
            Toast.makeText(this, "已保存；接口地址不含 /chat/completions，建议先测试连接",
                    Toast.LENGTH_LONG).show();
        } else if (settings.autoSend && settings.allowlist.isEmpty()) {
            Toast.makeText(this, "已保存；名单留空=对所有私聊自动发送",
                    Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show();
        }
        if (settings.diagnostics) {
            Diagnostics.log(this, "设置已保存",
                    "监听=" + settings.enabled
                            + " 自动发送=" + settings.autoSend
                            + " 严格标题=" + settings.strictChatCheck
                            + "\n无障碍运行中=" + WeChatAccessibilityService.isRunning());
            refreshDiagnosticsLog();
        }
    }

    private AppPreferences.Settings collect() {
        AppPreferences.Settings settings = new AppPreferences.Settings();
        settings.enabled = enabledSwitch.isChecked();
        settings.autoSend = autoSendSwitch.isChecked();
        settings.diagnostics = diagnosticsSwitch.isChecked();
        settings.blockSensitive = blockSensitiveSwitch.isChecked();
        settings.strictChatCheck = strictChatCheckSwitch.isChecked();
        settings.apiUrl = text(apiUrl);
        settings.apiKey = text(apiKey);
        settings.model = text(model);
        settings.systemPrompt = text(systemPrompt);
        settings.allowlist = text(allowlist);
        settings.temperature = AppPreferences.clampTemperature(
                parseFloat(text(temperature), AppPreferences.DEFAULT_TEMPERATURE));
        settings.maxTokens = AppPreferences.clampMaxTokens(
                parseInt(text(maxTokens), AppPreferences.DEFAULT_MAX_TOKENS));
        settings.delaySeconds = AppPreferences.clampDelay(
                parseInt(text(delaySeconds), AppPreferences.DEFAULT_DELAY_SECONDS));
        settings.cooldownMinutes = AppPreferences.clampCooldown(
                parseInt(text(cooldownMinutes), AppPreferences.DEFAULT_COOLDOWN_MINUTES));
        return settings;
    }

    private void openOverlaySettings() {
        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException error) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
        }
    }

    private void showTestResult(String message) {
        testResult.setVisibility(View.VISIBLE);
        testResult.setText(message);
    }

    private static String text(EditText field) {
        return field.getText().toString().trim();
    }

    private static float parseFloat(String value, float fallback) {
        try {
            return Float.parseFloat(value);
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }

    private void refreshPermissionStatus() {
        notificationStatus.setText(isNotificationListenerEnabled()
                ? "通知读取：已开启" : "通知读取：未开启");
        accessibilityStatus.setText(isAccessibilityEnabled()
                ? "自动发送：已开启" : "自动发送：未开启");
        overlayStatus.setText(Settings.canDrawOverlays(this)
                ? "后台弹出界面：已允许" : "后台弹出界面：未允许（全自动必需）");
    }

    private boolean isNotificationListenerEnabled() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), "enabled_notification_listeners");
        ComponentName component = new ComponentName(this, WeChatNotificationListener.class);
        return enabled != null && enabled.contains(component.flattenToString());
    }

    private boolean isAccessibilityEnabled() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        ComponentName component = new ComponentName(this, WeChatAccessibilityService.class);
        if (enabled == null) return false;
        TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
        splitter.setString(enabled);
        while (splitter.hasNext()) {
            ComponentName current = ComponentName.unflattenFromString(splitter.next());
            if (component.equals(current)) return true;
        }
        return false;
    }
}
