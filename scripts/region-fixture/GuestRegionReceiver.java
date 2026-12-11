package dev.pocketvm.regionprobe;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.NumberFormat;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

public final class GuestRegionReceiver extends BroadcastReceiver {
    private static final String PROVIDER = "pocketvm_region_test";
    private static final long MAX_FIX_AGE_NANOS = 600_000_000_000L;
    @Override
    public void onReceive(Context context, Intent intent) {
        if ("dev.pocketvm.regionprobe.SET_LOCALES".equals(intent.getAction())) {
            updateLocales(context, intent.getStringExtra("tags"));
            return;
        }
        if (!"dev.pocketvm.regionprobe.REGION_READ".equals(intent.getAction())) {
            return;
        }
        Bundle result = new Bundle();
        String locales = GuestRegionActivity.localeTags(context.getSystemService("locale"), "getSystemLocales");
        readSyntheticLocation(context, result, intent.getStringExtra("profile"));
        String localTime = ZonedDateTime.now().withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String number = NumberFormat.getNumberInstance().format(12345.67);
        String currency = NumberFormat.getCurrencyInstance().format(12345.67);
        Date sample = new Date(1704067200000L);
        String date = DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT).format(sample);
        Locale system = Locale.forLanguageTag(locales.split(",", 2)[0]);
        boolean matches = number.equals(NumberFormat.getNumberInstance(system).format(12345.67))
                && currency.equals(NumberFormat.getCurrencyInstance(system).format(12345.67))
                && date.equals(DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT, system)
                        .format(sample));
        String readings = String.join("|", locales, TimeZone.getDefault().getID(),
                localTime, result.getString("mockLocation"), result.getString("latitude", ""),
                result.getString("longitude", ""), Locale.getDefault(Locale.Category.FORMAT).toLanguageTag(),
                encoded(number), encoded(currency), encoded(date),
                GuestRegionActivity.localeTags(context.getResources().getConfiguration(), "getLocales").split(",", 2)[0],
                Boolean.toString(matches));
        setResult(Activity.RESULT_OK, "PVM_REGION_HELPER:" + readings, null);
    }

    private static String encoded(String sample) {
        return Base64.encodeToString(sample.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    // Vetro Android 15 only. The caller must separately verify the live system config.
    private void updateLocales(Context context, String tags) {
        if (tags == null || tags.length() > 350 || !tags.matches(
                "[a-zA-Z]{2,3}(-[a-zA-Z0-9]{1,8})*(,[a-zA-Z]{2,3}(-[a-zA-Z0-9]{1,8})*)*")
                || context.checkSelfPermission("android.permission.CHANGE_CONFIGURATION") != 0
                || !"vetro_arm64".equals(android.os.Build.DEVICE)
                || !"BP1A.250505.005.D1".equals(android.os.Build.ID)) {
            setResult(Activity.RESULT_CANCELED, "PVM_LANG_DENIED", null);
            return;
        }
        try {
            Class<?> listClass = Class.forName("android.os.LocaleList");
            Object list = listClass.getMethod("forLanguageTags", String.class).invoke(null, tags);
            if (!tags.equals(listClass.getMethod("toLanguageTags").invoke(list))) {
                setResult(Activity.RESULT_CANCELED, "PVM_LANG_INVALID", null);
                return;
            }
            Class.forName("com.android.internal.app.LocalePicker")
                    .getMethod("updateLocales", listClass).invoke(null, list);
            setResult(Activity.RESULT_OK, "PVM_LANG_REQUESTED", null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Throwable reason = e.getCause() == null ? e : e.getCause();
            setResult(Activity.RESULT_CANCELED, "PVM_LANG_UNAVAILABLE_" + reason.getClass().getSimpleName(), null);
        }
    }

    static void readSyntheticLocation(Context context, Bundle result, String profile) {
        String sample;
        switch (profile == null ? "" : profile) {
            case "tokyo":
                sample = "35.6762,139.6503";
                break;
            case "paris":
                sample = "48.8566,2.3522";
                break;
            case "new_york":
                sample = "40.7128,-74.0060";
                break;
            default:
                sample = "";
        }
        LocationManager manager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        result.putString("mockLocation", "unknown");
        if (manager == null) {
            return;
        }
        try {
            if (!manager.getAllProviders().contains(PROVIDER)) {
                result.putString("mockLocation", "false");
                return;
            }
            Location fix = manager.getLastKnownLocation(PROVIDER);
            if (fix == null || sample.isEmpty() || !manager.isProviderEnabled(PROVIDER)) {
                return;
            }
            long age = SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos();
            if (age < 0 || age > MAX_FIX_AGE_NANOS) {
                return;
            }
            String[] expected = sample.split(",");
            if (Boolean.TRUE.equals(Location.class.getMethod("isMock").invoke(fix))
                    && PROVIDER.equals(fix.getProvider())
                    && Math.abs(fix.getLatitude() - Double.parseDouble(expected[0])) < 0.00001
                    && Math.abs(fix.getLongitude() - Double.parseDouble(expected[1])) < 0.00001) {
                result.putString("mockLocation", "true");
                result.putString("latitude", String.format(Locale.ROOT, "%.4f", fix.getLatitude()));
                result.putString("longitude", String.format(Locale.ROOT, "%.4f", fix.getLongitude()));
            }
        } catch (ReflectiveOperationException | SecurityException ignored) {
            // Missing APIs or grants leave the synthetic location unverified.
        }
    }
}
