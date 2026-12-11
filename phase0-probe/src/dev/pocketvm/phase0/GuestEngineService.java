package dev.pocketvm.phase0;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.ResultReceiver;
import android.system.Os;

import com.max2idea.android.qube.jni.VMExecutor;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public final class GuestEngineService extends Service {
    static final String RECEIVER = "receiver";
    static final String DIRECTORY = "directory";
    static final String ERROR_TEXT = "error";
    static final int PREPARED = 1;
    static final int EXIT = 2;
    static final int ERROR = 3;
    static final String STDERR = "phase0-guest.stderr";
    private static final String LIBRARY = "libqemu-system-aarch64.so";
    private File runDirectory;
    private ResultReceiver observer;
    private boolean starting;
    private GuestLanguage console;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public synchronized int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && GuestRegion.ACTION.equals(intent.getAction())) {
            ResultReceiver result = intent.getParcelableExtra(GuestRegion.RECEIVER);
            String session = intent.getStringExtra(GuestRegion.SESSION);
            if (result != null && console != null && runDirectory != null && runDirectory.getAbsolutePath().equals(session)) {
                console.region(intent.getStringExtra(GuestRegion.OPERATION), intent.getStringExtra(GuestRegion.PROFILE), result);
            } else if (result != null) {
                GuestLanguage.regionError(result, "请先启动来宾");
            }
            if (!starting) stopSelf(startId);
            return START_NOT_STICKY;
        }
        ResultReceiver receiver = intent == null ? null : intent.getParcelableExtra(RECEIVER);
        if (receiver == null) {
            return START_NOT_STICKY;
        }
        observer = receiver;
        if (starting) {
            if (runDirectory != null) {
                report(PREPARED, runDirectory.getAbsolutePath(), null);
            }
            return START_NOT_STICKY;
        }
        starting = true;
        new Thread(this::runEngine, "aosp-tcg-engine").start();
        return START_NOT_STICKY;
    }

    private void runEngine() {
        int outcome = EXIT;
        String errorText = null;
        File run = null;
        try {
            if (!GuestBundle.installed(this) || !Process.is64Bit()) {
                throw new IOException("请先导入镜像，并使用 ARM64 Android 环境");
            }
            run = File.createTempFile("pvm-aosp-", ".run", getCacheDir());
            if (!run.delete() || !run.mkdir() || !new File(run, "keymaps").mkdir()) {
                throw new IOException("无法创建私有运行目录");
            }
            try (InputStream asset = getAssets().open("keymaps/en-us");
                 FileOutputStream keymap = new FileOutputStream(new File(run, "keymaps/en-us"))) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = asset.read(buffer)) != -1) {
                    keymap.write(buffer, 0, count);
                }
            }
            EngineProbeService.loadLibraries(this);
            try (FileOutputStream stderr = new FileOutputStream(new File(getCacheDir(), STDERR))) {
                Os.dup2(stderr.getFD(), 2);
            }
            System.loadLibrary("pvm-probe-trace");
            EngineProbeService.installExitTrace();
            synchronized (this) {
                runDirectory = run;
                report(PREPARED, run.getAbsolutePath(), null);
            }

            String result;
            try (GuestLanguage language = new GuestLanguage(this, run)) {
                synchronized (this) {
                    console = language;
                }
                result = launch(run, GuestBundle.directory(this));
            }
            if (!"VM shutdown".equals(result)) {
                throw new IOException("QEMU 结束 · " + result);
            }
        } catch (Exception | LinkageError error) {
            outcome = ERROR;
            errorText = error.getMessage();
        } finally {
            synchronized (this) {
                console = null;
            }
            if (run != null) {
                for (String name : new String[]{"qmp.sock", "screen.sock", "guest.ppm", "ui.in", "keymaps/en-us", "keymaps"}) {
                    new File(run, name).delete();
                }
                File serial = new File(run, "serial.log");
                if (serial.isFile()) {
                    serial.renameTo(new File(getCacheDir(), "phase0-guest-serial.log"));
                }
                run.delete();
            }
            report(outcome, null, errorText);
            stopSelf();
            Process.killProcess(Process.myPid());
        }
    }

    private String launch(File run, File image) throws Exception {
        String base = run.getAbsolutePath() + "/";
        String block = new File(image, "data.qcow2").getAbsolutePath();
        byte[] bytes = new byte[4096];
        int count;
        try (InputStream cmdline = new FileInputStream(new File(image, "cmdline"))) {
            count = cmdline.read(bytes);
            if (count < 1 || cmdline.read() != -1) {
                throw new IOException("镜像启动参数无效");
            }
        }
        String append = new String(bytes, 0, count, StandardCharsets.US_ASCII).trim();
        String[] arguments = {
            LIBRARY, "-L", base,
            "-nodefaults", "-no-user-config", "-S",
            "-machine", "virt,gic-version=3,its=off",
            "-accel", "tcg,thread=multi", "-cpu", "cortex-a53", "-smp", "4", "-m", "3072",
            "-global", "virtio-mmio.force-legacy=false",
            "-kernel", new File(image, "Image").getAbsolutePath(),
            "-initrd", new File(image, "initrd").getAbsolutePath(),
            "-append", append + " earlycon=pl011,mmio32,0x09000000",
            "-display", "none", "-monitor", "none", "-nic", "none", "-no-reboot",
            "-qmp", "unix:" + base + "qmp.sock,server=on,wait=off",
            "-qmp", "unix:" + base + "screen.sock,server=on,wait=off",
            "-chardev", "file,id=guest,path=" + base + "serial.log,input-path=" + base + "ui.in",
            "-serial", "chardev:guest",
            "-device", "virtio-gpu-device,xres=960,yres=600",
            "-device", "virtio-keyboard-device", "-device", "virtio-multitouch-device",
            "-drive", "file=" + block + ",format=qcow2,if=none,id=disk",
            "-device", "virtio-blk-device,drive=disk"
        };
        String libraryPath = new File(getApplicationInfo().nativeLibraryDir, LIBRARY).getAbsolutePath();
        return new VMExecutor().start(base, base, LIBRARY, libraryPath, arguments);
    }

    private synchronized void report(int type, String directory, String error) {
        if (observer != null) {
            Bundle message = new Bundle();
            message.putString(DIRECTORY, directory);
            message.putString(ERROR_TEXT, error);
            observer.send(type, message);
        }
    }
}
