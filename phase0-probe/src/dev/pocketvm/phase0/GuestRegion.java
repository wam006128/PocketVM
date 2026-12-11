package dev.pocketvm.phase0;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.ResultReceiver;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.Locale;

final class GuestRegion {
    static final String ACTION = "dev.pocketvm.phase0.REGION";
    static final String OPERATION = "region.operation";
    static final String PROFILE = "region.profile";
    static final String RECEIVER = "region.receiver";
    static final String SESSION = "region.session";
    static final String TIME_ZONE = "region.timeZone";
    static final String LOCALE = "region.locale";
    static final String APP_LOCALE = "region.appLocale";
    static final String FORMAT_LOCALE = "region.formatLocale";
    static final String FORMATS_MATCH = "region.formatsMatch";
    static final String NUMBER = "region.number";
    static final String CURRENCY = "region.currency";
    static final String DATE_TIME = "region.dateTime";
    static final String LOCAL_TIME = "region.localTime";
    static final String MOCK_LOCATION = "region.mockLocation";
    static final String LATITUDE = "region.latitude";
    static final String LONGITUDE = "region.longitude";
    static final String ERROR = "region.error";
    static final int FAILED = 0;
    static final int VERIFIED = 1;
    static final int PARTIAL = 2;
    static final String APPLY = "apply";
    static final String RESTORE = "restore";
    static final String READ = "read";
    static final String FLUSH = "flush";

    private static final String DEFAULT = "default";
    private static final long REQUEST_TIMEOUT_MS = 240000;

    private enum Profile {
        TOKYO("tokyo", "东京", "日语（日本）", "ja-JP", "Asia/Tokyo", 35.6762, 139.6503),
        PARIS("paris", "巴黎", "法语（法国）", "fr-FR", "Europe/Paris", 48.8566, 2.3522),
        NEW_YORK("new_york", "纽约", "英语（美国）", "en-US", "America/New_York", 40.7128, -74.0060);

        final String id;
        final String title;
        final String language;
        final String locale;
        final String timeZone;
        final double latitude;
        final double longitude;

        Profile(String id, String title, String language, String locale, String timeZone,
                double latitude, double longitude) {
            this.id = id;
            this.title = title;
            this.language = language;
            this.locale = locale;
            this.timeZone = timeZone;
            this.latitude = latitude;
            this.longitude = longitude;
        }

        static Profile find(String id) {
            for (Profile candidate : values()) {
                if (candidate.id.equals(id)) {
                    return candidate;
                }
            }
            return null;
        }

        boolean matchesCoordinates(double latitude, double longitude) {
            return Math.abs(this.latitude - latitude) < 0.00005
                && Math.abs(this.longitude - longitude) < 0.00005;
        }
    }

    private final GuestActivity activity;
    private final Handler main;
    private final SharedPreferences preferences;
    private final String instance;
    private String wanted;
    private String sessionDirectory;
    private boolean ready;
    private boolean reconciled;
    private int generation;
    private Runnable timeout;
    private Bundle actual;
    private String status;
    private AlertDialog dialog;
    private Spinner picker;
    private TextView planned;
    private TextView readback;
    private Button refresh;

    GuestRegion(GuestActivity activity, Handler main, String instance) {
        this.activity = activity;
        this.main = main;
        this.instance = instance;
        preferences = activity.getSharedPreferences("guest-region", Context.MODE_PRIVATE);
        String saved = preferences.getString(instance, DEFAULT);
        wanted = Profile.find(saved) == null ? DEFAULT : saved;
    }

    void attachSession(String directory) {
        sessionDirectory = directory;
    }

    void flushBeforeStop(ResultReceiver receiver) {
        Intent intent = new Intent(activity, GuestEngineService.class).setAction(ACTION);
        intent.putExtra(OPERATION, FLUSH);
        intent.putExtra(SESSION, sessionDirectory);
        intent.putExtra(RECEIVER, receiver);
        try {
            if (activity.startService(intent) != null) return;
        } catch (RuntimeException unavailable) {
            // Let the caller keep the VM open if the service could not be reached.
        }
        GuestLanguage.regionError(receiver, "无法连接来宾");
    }

    void setReady(boolean ready, boolean bootComplete) {
        this.ready = ready && bootComplete && sessionDirectory != null;
        if (this.ready && timeout == null && !reconciled) {
            reconcile();
        }
        render();
    }

    void endSession() {
        ready = reconciled = false;
        sessionDirectory = null;
        generation++;
        clearTimeout();
        status = null;
        actual = null;
        render();
    }

    void destroy() {
        if (dialog != null) {
            dialog.dismiss();
        }
        endSession();
    }

    void show() {
        if (dialog != null) {
            return;
        }
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(4), dp(24), dp(12));

        Profile[] profiles = Profile.values();
        String[] names = new String[profiles.length + 1];
        names[0] = "选择测试地区";
        int selected = 0;
        for (int i = 0; i < profiles.length; i++) {
            names[i + 1] = profiles[i].title;
            if (profiles[i].id.equals(wanted)) {
                selected = i + 1;
            }
        }
        picker = new Spinner(activity);
        picker.setContentDescription("测试地区");
        picker.setMinimumHeight(dp(48));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        picker.setAdapter(adapter);
        body.addView(picker, new LinearLayout.LayoutParams(-1, -2));
        picker.setSelection(selected);
        picker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                render();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                render();
            }
        });
        planned = section(body, "", 8);
        readback = section(body, "", 18);
        readback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        refresh = new Button(activity);
        refresh.setAllCaps(false);
        refresh.setText("重新读取来宾");
        refresh.setMinHeight(dp(48));
        refresh.setOnClickListener(view -> send(restorePending() ? RESTORE : READ, null));
        body.addView(refresh, new LinearLayout.LayoutParams(-2, -2));
        section(body, "核验会在来宾中安装地区诊断。锁定后，来宾会在切换语言时临时授予并撤回配置与写设置权限。桌面、快捷设置和设置保持中文。\n测试坐标仅供自有测试提供者使用。当前离线，公网出口与 VPN 未验证。", 12);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);
        dialog = new AlertDialog.Builder(activity)
            .setTitle("测试地区")
            .setView(scroll)
            .setPositiveButton("应用并锁定", null)
            .setNeutralButton("关闭模拟", null)
            .setNegativeButton("完成", null)
            .create();
        dialog.setOnDismissListener(closed -> {
            dialog = null;
            picker = null;
            planned = null;
            readback = null;
            refresh = null;
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            Profile profile = selectedProfile();
            if (profile != null) {
                choose(profile.id);
            }
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> choose(DEFAULT));
        render();
    }

    private Profile selectedProfile() {
        int index = picker.getSelectedItemPosition();
        return index > 0 ? Profile.values()[index - 1] : null;
    }

    private void choose(String value) {
        wanted = value;
        preferences.edit().putString(instance, value).putBoolean(instance + ".locale", true).apply();
        if (DEFAULT.equals(value)) {
            picker.setSelection(0);
        }
        reconciled = false;
        actual = null;
        status = DEFAULT.equals(value) ? "等待来宾恢复默认设置" : "已保存手动锁定，等待来宾核验";
        if (ready) {
            reconcile();
        }
        render();
    }

    private void reconcile() {
        reconciled = true;
        if (!DEFAULT.equals(wanted)) {
            if (!preferences.getBoolean(instance + ".locale", false)) {
                status = "旧版档案尚未启用语言切换。请确认后点「应用并锁定」。";
                return;
            }
            send(APPLY, wanted);
        } else if (restorePending()) {
            send(RESTORE, null);
        }
    }

    private boolean restorePending() {
        return DEFAULT.equals(wanted) && preferences.contains(instance);
    }

    private void send(String operation, String profile) {
        if (!ready || timeout != null) {
            return;
        }
        int request = ++generation;
        status = READ.equals(operation) ? "正在读取来宾" : "正在等待来宾写入和回读";
        actual = null;
        timeout = () -> finish(request, operation, profile, FAILED, null,
            "来宾回读超时，可以重新读取");
        main.postDelayed(timeout, REQUEST_TIMEOUT_MS);
        Intent intent = new Intent(activity, GuestEngineService.class).setAction(ACTION);
        intent.putExtra(OPERATION, operation);
        intent.putExtra(SESSION, sessionDirectory);
        if (profile != null) {
            intent.putExtra(PROFILE, profile);
        }
        intent.putExtra(RECEIVER, new ResultReceiver(main) {
            @Override
            protected void onReceiveResult(int code, Bundle data) {
                finish(request, operation, profile, code, data, null);
            }
        });
        try {
            if (activity.startService(intent) == null) {
                finish(request, operation, profile, FAILED, null, "引擎服务不可用");
            }
        } catch (RuntimeException error) {
            finish(request, operation, profile, FAILED, null, "无法连接引擎服务");
        }
        render();
    }

    private void finish(int request, String operation, String profile,
                        int code, Bundle data, String fallback) {
        if (request != generation || timeout == null) {
            return;
        }
        clearTimeout();
        actual = data;
        boolean verified = code == VERIFIED && complete(operation, profile, data);
        if (verified) {
            if (RESTORE.equals(operation)) {
                status = "已恢复来宾默认设置并核验";
                preferences.edit().remove(instance).remove(instance + ".locale").apply();
            } else if (APPLY.equals(operation)) {
                status = "已核验来宾时区、语言、格式和测试位置";
            } else if (DEFAULT.equals(wanted)) {
                status = "来宾状态已读取";
            } else {
                status = complete(APPLY, wanted, data)
                    ? "来宾离线档案已核验"
                    : "来宾实际设置与已保存的地区不同";
            }
        } else if (code == PARTIAL || code == VERIFIED) {
            status = "部分项目未核验";
            if (data != null && "formatMismatch".equals(data.getString(ERROR))) {
                status += "\n普通应用的语言或格式与系统设置不一致。";
            }
            if (data != null && "localeNeedsGuestSettings".equals(data.getString(ERROR))) {
                Profile requested = Profile.find(READ.equals(operation) ? data.getString(PROFILE) : profile);
                status += requested == null ? "\n可在来宾「设置 → 系统 → 语言」手动恢复原有语言。"
                    : "\n可在来宾「设置 → 系统 → 语言」选择" + requested.language
                        + "，再重新读取来宾。";
            }
        } else {
            String error = data == null ? fallback : data.getString(ERROR, fallback);
            if ("previousProfileRestored".equals(error)) {
                status = "应用失败，已回到上一次设置。请重新选择档案。";
            } else if ("localeAccessRestoreFailed".equals(error)) {
                status = "来宾临时权限未确认撤回，请重新读取来宾。";
            } else {
                status = error == null ? "无法核验来宾实际设置" : "无法核验来宾实际设置 · " + error;
            }
        }
        render();
    }

    private static boolean complete(String operation, String expected, Bundle data) {
        if (data == null || !hasText(data, TIME_ZONE) || !hasText(data, LOCALE)
                || !hasText(data, LOCAL_TIME) || !data.containsKey(MOCK_LOCATION)
                || !data.getBoolean(FORMATS_MATCH) || !hasText(data, NUMBER)
                || !hasText(data, CURRENCY) || !hasText(data, DATE_TIME)
                || !data.getString(LOCALE).equals(data.getString(APP_LOCALE))
                || !data.getString(LOCALE).equals(data.getString(FORMAT_LOCALE))) {
            return false;
        }
        boolean mock = data.getBoolean(MOCK_LOCATION);
        if (RESTORE.equals(operation)) {
            return !mock;
        }
        Profile profile = Profile.find(data.getString(PROFILE));
        boolean fixedSample = profile != null
            && profile.matchesCoordinates(data.getDouble(LATITUDE, Double.NaN), data.getDouble(LONGITUDE, Double.NaN));
        if (APPLY.equals(operation)) {
            return mock && fixedSample && profile.id.equals(expected)
                && profile.locale.equals(data.getString(LOCALE))
                && profile.timeZone.equals(data.getString(TIME_ZONE));
        }
        return !mock || fixedSample;
    }

    private void clearTimeout() {
        if (timeout != null) {
            main.removeCallbacks(timeout);
            timeout = null;
        }
    }

    private void render() {
        if (dialog == null || !dialog.isShowing()) {
            return;
        }
        Profile selected = selectedProfile();
        Profile saved = Profile.find(wanted);
        String summary = saved == null ? "已保存 · 关闭模拟" : "已保存 · 手动锁定 " + saved.title;
        if (selected != null) {
            summary += "\n预设时区  " + selected.timeZone + "\n来宾系统语言  " + selected.language
                + "\n固定模拟坐标  " + coordinates(selected.latitude, selected.longitude);
        }
        planned.setText(summary);
        String result = status == null ? (ready ? "可读取来宾当前设置" : "启动来宾后可核验") : status;
        if (actual != null) {
            result += readbackLines(actual);
        }
        readback.setText(result);
        boolean idle = timeout == null;
        picker.setEnabled(idle);
        refresh.setText(restorePending() ? "重新核验恢复" : "重新读取来宾");
        refresh.setEnabled(idle && ready);
        Button apply = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        apply.setText(ready ? "应用并锁定" : "保存并锁定");
        apply.setEnabled(idle && selected != null);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(idle && preferences.contains(instance));
    }

    private static String readbackLines(Bundle data) {
        String lines = field(data, LOCAL_TIME, "来宾时间（回读）")
            + field(data, TIME_ZONE, "来宾时区") + field(data, LOCALE, "系统语言")
            + field(data, APP_LOCALE, "应用语言") + field(data, FORMAT_LOCALE, "格式语言")
            + field(data, NUMBER, "数字示例") + field(data, CURRENCY, "金额示例")
            + field(data, DATE_TIME, "日期示例");
        if (!data.containsKey(MOCK_LOCATION)) {
            return lines;
        }
        if (!data.getBoolean(MOCK_LOCATION)) {
            return lines + "\n来宾测试提供者无模拟坐标";
        }
        Profile sample = Profile.find(data.getString(PROFILE));
        double latitude = data.getDouble(LATITUDE, Double.NaN);
        double longitude = data.getDouble(LONGITUDE, Double.NaN);
        if (sample != null && sample.matchesCoordinates(latitude, longitude)) {
            return lines + "\n测试提供者固定模拟坐标  " + coordinates(latitude, longitude);
        }
        return lines + "\n未核验测试提供者的固定模拟坐标";
    }

    private static boolean hasText(Bundle data, String key) {
        String value = data.getString(key);
        return value != null && !value.isEmpty();
    }

    private static String field(Bundle data, String key, String label) {
        return hasText(data, key) ? "\n" + label + "  " + data.getString(key) : "";
    }

    private static String coordinates(double latitude, double longitude) {
        return String.format(Locale.ROOT, "%.4f, %.4f", latitude, longitude);
    }

    private TextView section(LinearLayout body, String value, int top) {
        TextView text = new TextView(activity);
        text.setText(value);
        text.setTextSize(14);
        text.setPadding(0, dp(top), 0, 0);
        body.addView(text, new LinearLayout.LayoutParams(-1, -2));
        return text;
    }

    private int dp(int value) {
        return (int) (activity.getResources().getDisplayMetrics().density * value + 0.5f);
    }
}
