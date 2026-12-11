package dev.pocketvm.phase0;

import android.content.Context;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

final class GuestLanguage implements AutoCloseable {
    private static final String PROMPT = "console:/ $";
    private final FileDescriptor pipe;
    private final Thread sender;
    private final Context context;
    private final File serial;
    private final ExecutorService regionWorker = Executors.newSingleThreadExecutor();
    private volatile boolean shellReady;
    private boolean regionBusy;

    GuestLanguage(Context context, File run) throws IOException, ErrnoException {
        this.context = context.getApplicationContext();
        serial = new File(run, "serial.log");
        byte[] command;
        try (InputStream source = context.getAssets().open("guest-ui-language.sh")) {
            ByteArrayOutputStream script = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int count;
            while ((count = source.read(buffer)) != -1) {
                script.write(buffer, 0, count);
            }
            String encoded = Base64.encodeToString(script.toByteArray(), Base64.NO_WRAP);
            command = ("echo '" + encoded + "' | base64 -d | /system/bin/sh\r").getBytes(StandardCharsets.US_ASCII);
            if (command.length >= 4096) {
                throw new IOException("来宾语言脚本超出串口行长度");
            }
        }
        String path = new File(run, "ui.in").getAbsolutePath();
        Os.mkfifo(path, 0600);
        // Hold the reader and writer from before QEMU opens the FIFO until exit.
        pipe = Os.open(path, OsConstants.O_RDWR | OsConstants.O_NONBLOCK, 0);
        sender = new Thread(() -> sendAtPrompt(new File(run, "serial.log"), command), "guest-ui-locale");
        sender.start();
    }

    private void sendAtPrompt(File log, byte[] command) {
        long offset = 0;
        String suffix = "";
        byte[] bytes = new byte[8192];
        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (log.isFile()) {
                    try (RandomAccessFile input = new RandomAccessFile(log, "r")) {
                        input.seek(offset);
                        int count;
                        while ((count = input.read(bytes)) > 0) {
                            offset += count;
                            String text = suffix + new String(bytes, 0, count, StandardCharsets.US_ASCII);
                            if (text.contains(PROMPT)) {
                                if (Os.write(pipe, command, 0, command.length) != command.length) {
                                    throw new IOException("来宾串口写入不完整");
                                }
                                shellReady = true;
                                return;
                            }
                            suffix = text.substring(Math.max(0, text.length() - PROMPT.length() + 1));
                        }
                    }
                }
                Thread.sleep(500);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | ErrnoException error) {
            android.util.Log.w("PocketVM", "Guest display language command unavailable", error);
        }
    }

    synchronized void region(String operation, String profile, ResultReceiver receiver) {
        String verb;
        if (GuestRegion.READ.equals(operation) || GuestRegion.RESTORE.equals(operation) || GuestRegion.FLUSH.equals(operation)) {
            verb = operation;
        } else if (GuestRegion.APPLY.equals(operation)
                && ("tokyo".equals(profile) || "paris".equals(profile) || "new_york".equals(profile))) {
            verb = profile;
        } else {
            regionError(receiver, "未知地区操作");
            return;
        }
        if (!shellReady || regionBusy || regionWorker.isShutdown()) {
            regionError(receiver, regionBusy ? "另一项地区操作正在执行" : "来宾地区服务尚未就绪");
            return;
        }
        regionBusy = true;
        regionWorker.execute(() -> {
            try {
                runRegion(verb, receiver);
            } catch (Exception error) {
                regionError(receiver, "来宾地区验证未完成 · " + error.getMessage());
            } finally {
                synchronized (GuestLanguage.this) {
                    regionBusy = false;
                }
            }
        });
    }

    static void regionError(ResultReceiver receiver, String message) {
        Bundle result = new Bundle();
        result.putString(GuestRegion.ERROR, message);
        receiver.send(GuestRegion.FAILED, result);
    }

    private void runRegion(String verb, ResultReceiver receiver) throws Exception {
        String id = UUID.randomUUID().toString().replace("-", "");
        try (RandomAccessFile responses = new RandomAccessFile(serial, "r")) {
            responses.seek(responses.length());
            if (GuestRegion.FLUSH.equals(verb)) {
                sendLine("sync && printf '\\nPVM_SYNC_%s\\n' " + id);
                awaitLine(responses, "PVM_SYNC_" + id, SystemClock.elapsedRealtime() + 45000);
                receiver.send(GuestRegion.VERIFIED, new Bundle());
                return;
            }
            String ready = "PVM_T_" + id;
            sendLine("umask 077; pvm_dir=$(mktemp -d /data/local/tmp/pvm-region.XXXXXXXX) && printf '\\nPVM_T_%s\\n' " + id);
            awaitLine(responses, ready, SystemClock.elapsedRealtime() + 30000);
            try {
                stage(responses, id, "guest-region.sh");
                stage(responses, id, "guest-region-helper.apk");
                sendLine("/system/bin/sh \"$pvm_dir/guest-region.sh\" " + id + " " + verb);
                String field = "PVM_REGION_VALUE:" + id + ":";
                String end = "PVM_REGION_RESULT:" + id + ":";
                long deadline = SystemClock.elapsedRealtime() + 140000;
                Bundle result = new Bundle();
                while (true) {
                    String line = awaitLine(responses, "PVM_REGION_", deadline);
                    if (line.startsWith(field)) {
                        String pair = line.substring(field.length());
                        int split = pair.indexOf('=');
                        if (split > 0) {
                            putValue(result, pair.substring(0, split), pair.substring(split + 1));
                        }
                    } else if (line.startsWith(end)) {
                        String status = line.substring(end.length());
                        int code = GuestRegion.FAILED;
                        if ("OK".equals(status)) code = GuestRegion.VERIFIED;
                        if ("PARTIAL".equals(status)) code = GuestRegion.PARTIAL;
                        receiver.send(code, result);
                        return;
                    }
                }
            } finally {
                // pvm_dir is created by the guest shell in the same session. Remove only our known files.
                try {
                    sendLine("rm -f \"$pvm_dir/guest-region.sh\" \"$pvm_dir/guest-region-helper.apk\"; rmdir \"$pvm_dir\"; unset pvm_dir pvm_part");
                } catch (Exception ignored) {
                    android.util.Log.w("PocketVM", "Guest temporary region directory cleanup could not be confirmed");
                }
            }
        }
    }

    private void stage(RandomAccessFile responses, String id, String asset) throws Exception {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (InputStream input = context.getAssets().open(asset);
             GZIPOutputStream gzip = new GZIPOutputStream(zipped)) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                gzip.write(buffer, 0, count);
            }
        }
        String encoded = Base64.encodeToString(zipped.toByteArray(), Base64.NO_WRAP);
        sendLine("pvm_part=''");
        for (int start = 0; start < encoded.length(); start += 768) {
            String token = id + "_" + start;
            sendLine("pvm_part=$pvm_part'" + encoded.substring(start, Math.min(start + 768, encoded.length()))
                    + "'; printf '\\nPVM_PART_%s\\n' " + token);
            awaitLine(responses, "PVM_PART_" + token, SystemClock.elapsedRealtime() + 30000);
        }
        sendLine("printf %s \"$pvm_part\" | base64 -d | gzip -d > \"$pvm_dir/" + asset
                + "\" && chmod 400 \"$pvm_dir/" + asset + "\" && printf '\\nPVM_FILE_%s\\n' " + id);
        awaitLine(responses, "PVM_FILE_" + id, SystemClock.elapsedRealtime() + 30000);
    }

    private static void putValue(Bundle result, String key, String value) {
        switch (key) {
            case "timeZone": result.putString(GuestRegion.TIME_ZONE, value); break;
            case "locale": result.putString(GuestRegion.LOCALE, value); break;
            case "appLocale": result.putString(GuestRegion.APP_LOCALE, value); break;
            case "formatLocale": result.putString(GuestRegion.FORMAT_LOCALE, value); break;
            case "number": result.putString(GuestRegion.NUMBER, sample(value)); break;
            case "currency": result.putString(GuestRegion.CURRENCY, sample(value)); break;
            case "dateTime": result.putString(GuestRegion.DATE_TIME, sample(value)); break;
            case "formatsMatch": result.putBoolean(GuestRegion.FORMATS_MATCH, "true".equals(value)); break;
            case "localTime": result.putString(GuestRegion.LOCAL_TIME, value); break;
            case "profile": result.putString(GuestRegion.PROFILE, value); break;
            case "detail": result.putString(GuestRegion.ERROR, value); break;
            case "mockLocation":
                if ("true".equals(value) || "false".equals(value)) {
                    result.putBoolean(GuestRegion.MOCK_LOCATION, Boolean.parseBoolean(value));
                }
                break;
            case "latitude": result.putDouble(GuestRegion.LATITUDE, Double.parseDouble(value)); break;
            case "longitude": result.putDouble(GuestRegion.LONGITUDE, Double.parseDouble(value)); break;
            default: break;
        }
    }

    private static String sample(String value) {
        if (value.length() > 256 || !value.matches("[A-Za-z0-9+/]+={0,2}")) return "";
        String decoded = new String(Base64.decode(value, Base64.NO_WRAP), StandardCharsets.UTF_8);
        return decoded.matches(".*[\\p{Cntrl}\\u2028\\u2029\\uFFFD].*") ? "" : decoded;
    }

    private void sendLine(String line) throws Exception {
        byte[] bytes = (line + "\r").getBytes(StandardCharsets.US_ASCII);
        if (bytes.length >= 4096 || Os.write(pipe, bytes, 0, bytes.length) != bytes.length) {
            throw new IOException("地区指令写入失败");
        }
    }

    private static String awaitLine(RandomAccessFile input, String prefix, long deadline) throws Exception {
        while (SystemClock.elapsedRealtime() < deadline) {
            long start = input.getFilePointer();
            String line = input.readLine();
            if (line != null && input.getFilePointer() > start) {
                long end = input.getFilePointer();
                input.seek(end - 1);
                int last = input.read();
                if (last == '\n' || last == '\r') {
                    if (line.startsWith(prefix)) return line.trim();
                    continue;
                }
                input.seek(start);
            }
            Thread.sleep(100);
        }
        throw new IOException("等待来宾回读超时");
    }

    @Override public void close() throws ErrnoException {
        synchronized (this) {
            shellReady = false;
            regionWorker.shutdownNow();
        }
        sender.interrupt();
        boolean interrupted = false;
        while (sender.isAlive()) {
            try {
                sender.join();
            } catch (InterruptedException stop) {
                interrupted = true;
            }
        }
        while (!regionWorker.isTerminated()) {
            try {
                regionWorker.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException stop) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        Os.close(pipe);
    }
}
