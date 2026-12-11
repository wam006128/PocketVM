package dev.pocketvm.phase0;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;

import com.max2idea.android.qube.jni.VMExecutor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class EngineProbeService extends Service {
    static final String REPORTER = "reporter";
    static final String MESSAGE = "message";
    static final int PROGRESS = 0;
    static final int PASS = 1;
    static final int FAIL = 2;
    static final String ENGINE_STDERR = "phase0-engine.stderr";
    private static final String TAG = "PocketVMPhase0";
    private static final String LIBRARY = "libqemu-system-aarch64.so";
    private static final String GUEST_MARKER = "POCKETVM_ARM64_VIRTIO_BLOCK";
    private boolean started;

    static native int installExitTrace();

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ResultReceiver reporter = intent == null ? null : intent.getParcelableExtra(REPORTER);
        if (reporter == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (started) {
            report(reporter, FAIL, "FAIL 引擎进程已有探针运行");
        } else {
            started = true;
            new Thread(() -> runProbe(reporter, startId), "probe-verifier").start();
        }
        return START_NOT_STICKY;
    }

    private void runProbe(ResultReceiver reporter, int startId) {
        File directory = null;
        String outcome;
        int code;
        try {
            int uid = Process.myUid();
            if (uid < 10000 || !Process.is64Bit()
                || !Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")) {
                throw new IOException("要求使用 ARM64 普通应用进程，当前 UID " + uid);
            }
            report(reporter, PROGRESS, "应用 UID " + uid + "，64 位 ARM 引擎进程");
            directory = createProbeDirectory();
            createFixtures(directory);
            loadLibraries(this);
            try (FileOutputStream diagnostics = new FileOutputStream(new File(getCacheDir(), ENGINE_STDERR))) {
                Os.dup2(diagnostics.getFD(), 2);
            }
            System.loadLibrary("pvm-probe-trace");
            if (installExitTrace() != 0) {
                throw new IOException("无法注册探针进程退出诊断");
            }

            File work = directory;
            FutureTask<String> vm = new FutureTask<>(() -> runQemu(work));
            long deadline = SystemClock.elapsedRealtime() + 30000;
            new Thread(vm, "qemu-tcg").start();
            verifyGuest(reporter, directory, vm, deadline);
            String result = vm.get(remaining(deadline), TimeUnit.MILLISECONDS);
            if (!"VM shutdown".equals(result)) {
                throw new IOException("QEMU 返回 " + result);
            }
            code = PASS;
            outcome = "PASS Guest 通过串口收到输入，以 PSCI 关机，QEMU JNI 正常返回";
        } catch (Exception | LinkageError error) {
            code = FAIL;
            outcome = "FAIL " + error.getClass().getSimpleName() + " " + error.getMessage();
        }
        if (directory != null) {
            for (String name : new String[]{"qmp.sock", "uart.sock", "probe.bin", "disk.raw", "keymaps/en-us", "keymaps"}) {
                new File(directory, name).delete();
            }
            directory.delete();
        }
        report(reporter, code, outcome);
        stopSelf(startId);
        // The service owns this process. QEMU has global state and may still be running on timeout.
        Process.killProcess(Process.myPid());
    }

    private File createProbeDirectory() throws IOException {
        File directory = File.createTempFile("pvm-", ".run", getCacheDir());
        if (!directory.delete() || !directory.mkdir()) {
            throw new IOException("无法创建应用私有探针目录");
        }
        return directory;
    }

    private void createFixtures(File directory) throws IOException {
        copyAsset("probe.bin", directory);
        if (!new File(directory, "keymaps").mkdir()) {
            throw new IOException("无法创建探针键盘布局目录");
        }
        copyAsset("keymaps/en-us", directory);
        try (FileOutputStream disk = new FileOutputStream(new File(directory, "disk.raw"))) {
            disk.write(new byte[512]);
        }
    }

    private void copyAsset(String asset, File directory) throws IOException {
        try (InputStream source = getAssets().open(asset);
             FileOutputStream output = new FileOutputStream(new File(directory, asset))) {
            byte[] buffer = new byte[512];
            int count;
            while ((count = source.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
        }
    }

    static void loadLibraries(Context context) {
        for (String name : new String[]{"compat-qube", "compat-musl", "glib-2.0", "pixman-1"}) {
            System.loadLibrary(name);
        }
        if (new File(context.getApplicationInfo().nativeLibraryDir, "libvirglrenderer.so").isFile()) {
            System.loadLibrary("epoxy");
            System.loadLibrary("virglrenderer");
        }
        System.loadLibrary("qube");
        System.loadLibrary("qemu-system-aarch64");
    }

    private String runQemu(File directory) {
        String base = directory.getPath() + "/";
        String libraryPath = new File(getApplicationInfo().nativeLibraryDir, LIBRARY).getPath();
        String[] arguments = {
            LIBRARY,
            "-L", base,
            "-machine", "virt-7.2,secure=off,virtualization=off",
            "-accel", "tcg",
            "-cpu", "cortex-a57",
            "-m", "128M",
            "-S",
            "-nodefaults",
            "-no-user-config",
            "-display", "none",
            "-monitor", "none",
            "-nic", "none",
            "-qmp", "unix:" + base + "qmp.sock,server=on,wait=off",
            "-chardev", "socket,id=probe-uart,path=" + base + "uart.sock,server=on,wait=off",
            "-serial", "chardev:probe-uart",
            "-device", "loader,file=" + base + "probe.bin,addr=0x40100000,cpu-num=0,force-raw=on",
            "-blockdev", "driver=file,node-name=probe-file,filename=" + base + "disk.raw,read-only=on",
            "-blockdev", "driver=raw,node-name=probe-disk,file=probe-file,read-only=on",
            "-device", "virtio-blk-device,drive=probe-disk,id=probe-blk"
        };
        return new VMExecutor().start(base, base, LIBRARY, libraryPath, arguments);
    }

    private void verifyGuest(ResultReceiver reporter, File directory, FutureTask<String> vm,
                             long deadline) throws Exception {
        try (LocalSocket control = connect(new File(directory, "qmp.sock"), vm, deadline);
             LocalSocket serial = connect(new File(directory, "uart.sock"), vm, deadline)) {
            Qmp qmp = new Qmp(control, deadline);
            JSONObject version = qmp.read().getJSONObject("QMP").getJSONObject("version")
                .getJSONObject("qemu");
            qmp.command("qmp_capabilities");
            qmp.requireState("prelaunch");
            report(reporter, PROGRESS, "PASS QMP 本地连接，QEMU " + version.getInt("major") + "."
                + version.getInt("minor") + "." + version.getInt("micro"));

            JSONArray blocks = qmp.command("query-block").getJSONArray("return");
            boolean readOnlyDisk = false;
            for (int i = 0; i < blocks.length(); i++) {
                JSONObject inserted = blocks.getJSONObject(i).optJSONObject("inserted");
                if (inserted != null && "probe-disk".equals(inserted.optString("node-name"))) {
                    readOnlyDisk = inserted.optBoolean("ro");
                    break;
                }
            }
            if (!readOnlyDisk) {
                throw new IOException("QMP 未找到只读探针磁盘");
            }

            qmp.command("cont");
            qmp.requireState("running");
            serial.setSoTimeout(remaining(deadline));
            BufferedReader uart = new BufferedReader(new InputStreamReader(serial.getInputStream(),
                StandardCharsets.US_ASCII));
            if (!GUEST_MARKER.equals(uart.readLine())) {
                throw new IOException("未收到 ARM64 Guest 的 VirtIO 串口标记");
            }
            report(reporter, PROGRESS, "PASS ARM64 Guest 指令执行，识别只读 VirtIO 块设备");

            qmp.command("stop");
            qmp.requireState("paused");
            qmp.command("cont");
            qmp.requireState("running");
            report(reporter, PROGRESS, "PASS QMP 暂停和恢复");

            serial.getOutputStream().write('q');
            qmp.requireGuestShutdown();
        }
    }

    private static LocalSocket connect(File file, FutureTask<String> vm, long deadline) throws Exception {
        while (true) {
            remaining(deadline);
            if (vm.isDone()) {
                throw new IOException("QEMU 在套接字就绪前停止 " + vm.get());
            }
            LocalSocket socket = new LocalSocket();
            try {
                socket.connect(new LocalSocketAddress(file.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                return socket;
            } catch (IOException waiting) {
                socket.close();
                Thread.sleep(50);
            }
        }
    }

    private static int remaining(long deadline) throws IOException {
        long time = deadline - SystemClock.elapsedRealtime();
        if (time <= 0) {
            throw new IOException("30 秒探针超时");
        }
        return (int) time;
    }

    private static void report(ResultReceiver receiver, int code, String message) {
        Log.i(TAG, message);
        Bundle data = new Bundle();
        data.putString(MESSAGE, message);
        receiver.send(code, data);
    }

    private static final class Qmp {
        private final LocalSocket socket;
        private final BufferedReader input;
        private final long deadline;
        private int nextId;

        Qmp(LocalSocket socket, long deadline) throws IOException {
            this.socket = socket;
            this.deadline = deadline;
            input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        }

        JSONObject read() throws Exception {
            socket.setSoTimeout(remaining(deadline));
            String line = input.readLine();
            if (line == null) {
                throw new IOException("QMP 套接字提前关闭");
            }
            return new JSONObject(line);
        }

        JSONObject command(String name) throws Exception {
            int id = ++nextId;
            JSONObject request = new JSONObject();
            request.put("execute", name);
            request.put("id", id);
            socket.getOutputStream().write((request + "\n").getBytes(StandardCharsets.UTF_8));
            for (;;) {
                JSONObject response = read();
                if (response.optInt("id", -1) == id) {
                    if (response.has("error")) {
                        throw new IOException("QMP " + name + " " + response.getJSONObject("error"));
                    }
                    return response;
                }
            }
        }

        void requireState(String state) throws Exception {
            JSONObject status = command("query-status").getJSONObject("return");
            if (!state.equals(status.getString("status")) || status.getBoolean("running") != state.equals("running")) {
                throw new IOException("QMP 状态与预期 " + state + " 不符");
            }
        }

        void requireGuestShutdown() throws Exception {
            for (;;) {
                JSONObject event = read();
                if ("SHUTDOWN".equals(event.optString("event"))) {
                    JSONObject data = event.getJSONObject("data");
                    if (data.optBoolean("guest") && "guest-shutdown".equals(data.optString("reason"))) {
                        return;
                    }
                    throw new IOException("QMP 关机事件并非由 Guest 发起");
                }
            }
        }
    }
}
