package dev.pocketvm.regionprobe;

import android.app.Activity;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;
import java.lang.reflect.Method;
import java.text.DateFormat;
import java.text.NumberFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

public final class GuestRegionActivity extends Activity {
    private static final String TAG = "PvmRegion";
    private static final String PROVIDER = "pocketvm_synthetic_example";
    private static final double LATITUDE = 12.3456;
    private static final double LONGITUDE = -45.6789;

    @Override
    protected void onResume() {
        super.onResume();
        display();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        display();
    }

    private void display() {
        Map<String, String> readings = new LinkedHashMap<>();
        readings.put("android", Build.VERSION.RELEASE + " / API " + Build.VERSION.SDK_INT);
        readings.put("systemLocales", localeTags(getSystemService("locale"), "getSystemLocales"));
        readings.put("appLocales", localeTags(getResources().getConfiguration(), "getLocales"));
        readings.put("formatLocale", Locale.getDefault(Locale.Category.FORMAT).toLanguageTag());
        readings.put("timeZone", TimeZone.getDefault().getID());
        readings.put("number", NumberFormat.getNumberInstance().format(12345.67));
        readings.put("currency", NumberFormat.getCurrencyInstance().format(12345.67));
        Date sample = new Date(1704067200000L); // 2024-01-01T00:00:00Z
        readings.put("dateTime", DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT).format(sample));
        readings.put("syntheticLocation", syntheticLocation());

        String token = getIntent().getStringExtra("reportId");
        boolean report = token != null && token.matches("[a-f0-9]{32}");
        StringBuilder body = new StringBuilder("PocketVM 地区诊断\n");
        body.append("日期、金额和定位均为固定测试样本。\n");
        body.append("系统语言、时区和格式均由来宾 Android 回读。\n");
        String[] labels = {"系统版本", "系统语言", "应用语言", "格式语言", "时区", "数字",
                "货币", "日期与时间", "测试位置"};
        int row = 0;
        for (Map.Entry<String, String> entry : readings.entrySet()) {
            body.append('\n').append(labels[row++]).append('\n').append(entry.getValue()).append('\n');
            if (report) {
                Log.i(TAG, token + " " + entry.getKey() + "=" + entry.getValue());
            }
        }
        TextView text = new TextView(this);
        text.setText(body);
        text.setTextSize(17);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        text.setPadding(padding, padding, padding, padding);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        setContentView(scroll);
    }

    // These public Android APIs postdate the API 23 compile-time jar.
    static String localeTags(Object object, String publicGetter) {
        if (object == null) {
            return "unavailable";
        }
        try {
            Method getter = object.getClass().getMethod(publicGetter);
            Object locales = getter.invoke(object);
            return (String) locales.getClass().getMethod("toLanguageTags").invoke(locales);
        } catch (ReflectiveOperationException e) {
            return "unavailable";
        }
    }

    private String syntheticLocation() {
        for (String profile : new String[] {"tokyo", "paris", "new_york"}) {
            Bundle fix = new Bundle();
            GuestRegionReceiver.readSyntheticLocation(this, fix, profile);
            if ("true".equals(fix.getString("mockLocation"))) {
                return fix.getString("latitude") + "," + fix.getString("longitude")
                        + " mock=true provider=pocketvm_region_test";
            }
            if ("false".equals(fix.getString("mockLocation"))) break;
            if ("new_york".equals(profile)) return "测试点未核验或已过期";
        }
        LocationManager manager = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (manager == null) {
            return "unavailable";
        }
        try {
            if (!manager.getAllProviders().contains(PROVIDER)) {
                return "absent";
            }
            Location fix = manager.getLastKnownLocation(PROVIDER);
            if (fix == null) {
                return "absent";
            }
            boolean mock = Boolean.TRUE.equals(Location.class.getMethod("isMock").invoke(fix));
            if (mock && PROVIDER.equals(fix.getProvider())
                    && Math.abs(fix.getLatitude() - LATITUDE) < 0.00001
                    && Math.abs(fix.getLongitude() - LONGITUDE) < 0.00001) {
                return "12.3456,-45.6789 mock=true provider=" + PROVIDER;
            }
            return "unrecognized";
        } catch (ReflectiveOperationException | SecurityException e) {
            return "unavailable";
        }
    }
}
