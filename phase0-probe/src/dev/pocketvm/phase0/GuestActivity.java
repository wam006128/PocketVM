package dev.pocketvm.phase0;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class GuestActivity extends Activity implements GuestDisplay.Listener {
    private static final int OPEN_IMAGE = 41;
    private static final long CONNECT_TIMEOUT = 60000;
    private static final long RECONNECT_TIMEOUT = 30000;
    private final Handler main = new Handler();
    private final ScheduledThreadPoolExecutor worker = newWorker("pvm-control");
    private final ScheduledThreadPoolExecutor displayWorker = newWorker("pvm-display");
    private final AtomicBoolean frameQueued = new AtomicBoolean();
    private GuestRegion region;
    private GuestDisplay screen;
    private TextView notice;
    private TextView progress;
    private Button primary;
    private Button pause;
    private Button home;
    private Button back;
    private Button close;
    private GuestQmp qmp;
    private GuestQmp screenQmp;
    private long retryUntil;
    private boolean previouslyConnected;
    private boolean bootSeen;
    private boolean active;
    private boolean connected;
    private volatile boolean paused;
    private volatile boolean visible;
    private boolean importing;
    private boolean firstFrame;
    private boolean guestBootComplete;
    private boolean syncing;
    private boolean receivedPreparation;
    private boolean previousPressed;
    private long lastMoveAt;
    private volatile int session;
    private volatile boolean destroyed;

    private static ScheduledThreadPoolExecutor newWorker(String name) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> new Thread(task, name));
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
        return executor;
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        region = new GuestRegion(this, main, GuestBundle.directory(this).getName());
        createControls();
        updateButtons();
        notice.setText(GuestBundle.installed(this) ? "Android 15 镜像已就绪" : "请导入 PocketVM Android 15 镜像包");
    }

    private void createControls() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff12171d);
        int pad = dp(16);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(pad + insets.getSystemWindowInsetLeft(), dp(8) + insets.getSystemWindowInsetTop(),
                pad + insets.getSystemWindowInsetRight(), dp(8) + insets.getSystemWindowInsetBottom());
            return insets;
        });

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label("PocketVM", 21);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, dp(48), 1));
        header.addView(button("测试地区", region::show));
        primary = button("导入镜像", this::primaryAction);
        header.addView(primary);
        root.addView(header);

        FrameLayout canvas = new FrameLayout(this);
        screen = new GuestDisplay(this);
        screen.setContentDescription("Android 来宾控制台");
        screen.setListener(this);
        canvas.addView(screen, new FrameLayout.LayoutParams(-1, -1));
        progress = label("", 15);
        progress.setGravity(Gravity.CENTER);
        progress.setPadding(pad, pad, pad, pad);
        canvas.addView(progress, new FrameLayout.LayoutParams(-1, -1));
        root.addView(canvas, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER);
        back = button("返回", () -> keyTap("ac_back"));
        home = button("主屏幕", () -> keyTap("ac_home"));
        pause = button("暂停", this::togglePause);
        close = button("停止", this::confirmStop);
        for (Button control : new Button[]{back, home, pause, close}) {
            actions.addView(control, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        root.addView(actions);
        notice = label("", 13);
        notice.setTextColor(0xffbdcbd8);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(notice);
        setContentView(root);
        root.requestApplyInsets();
    }

    private int dp(int value) {
        return (int) (getResources().getDisplayMetrics().density * value + 0.5f);
    }

    private TextView label(String text, int size) {
        TextView label = new TextView(this);
        label.setTextColor(Color.WHITE);
        label.setTextSize(size);
        label.setText(text);
        label.setGravity(Gravity.CENTER_VERTICAL);
        return label;
    }

    private Button button(String text, Runnable action) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void updateButtons() {
        boolean present = GuestBundle.installed(this);
        primary.setText(present ? "启动 Android" : "导入镜像");
        primary.setEnabled(!active && !importing);
        back.setEnabled(connected && !paused && firstFrame);
        home.setEnabled(connected && !paused && firstFrame);
        pause.setEnabled(connected && !syncing);
        pause.setText(paused ? "恢复" : "暂停");
        close.setEnabled(connected && !syncing);
        updateRegionAvailability();
        if (!active && !importing) {
            progress.setVisibility(View.VISIBLE);
            progress.setText(present ? "启动后在这里显示 Android 桌面" : "导入与本 APK 匹配的 Android 15 ZIP");
        }
    }

    private void primaryAction() {
        if (GuestBundle.installed(this)) {
            startGuest();
        } else {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*");
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(picker, OPEN_IMAGE);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == OPEN_IMAGE && result == RESULT_OK && data != null && data.getData() != null) {
            importImage(data.getData());
        }
    }

    private void importImage(Uri uri) {
        importing = true;
        updateButtons();
        progress.setText("正在校验并导入镜像…");
        notice.setText("正在复制到应用私有存储");
        worker.execute(() -> {
            try {
                GuestBundle.install(getApplicationContext(), uri, (copied, total) -> main.post(() -> {
                    if (!destroyed) {
                        progress.setText(String.format(Locale.ROOT, "正在导入镜像 %d%%", copied * 100 / total));
                    }
                }));
                main.post(() -> finishImport("镜像校验通过，可以启动 Android"));
            } catch (Exception error) {
                main.post(() -> finishImport("导入失败 · " + error.getMessage()));
            }
        });
    }

    private void finishImport(String message) {
        if (destroyed) {
            return;
        }
        importing = false;
        updateButtons();
        notice.setText(message);
    }

    private void startGuest() {
        int current = ++session;
        active = true;
        firstFrame = false;
        guestBootComplete = false;
        receivedPreparation = false;
        updateButtons();
        progress.setVisibility(View.VISIBLE);
        progress.setText("正在启动 Android…");
        notice.setText("正在连接本地 QEMU 引擎");
        ResultReceiver receiver = new ResultReceiver(main) {
            @Override
            protected void onReceiveResult(int code, Bundle data) {
                if (!isCurrent(current)) {
                    return;
                }
                if (code == GuestEngineService.PREPARED) {
                    String directory = data.getString(GuestEngineService.DIRECTORY);
                    if (!receivedPreparation && directory != null) {
                        receivedPreparation = true;
                        region.attachSession(directory);
                        File run = new File(directory);
                        worker.execute(() -> {
                            retryUntil = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT;
                            previouslyConnected = false;
                            maintainControl(current, run);
                        });
                        displayWorker.execute(() -> {
                            bootSeen = false;
                            refresh(current, run);
                        });
                    }
                } else {
                    finishSession(current, code == GuestEngineService.EXIT ? "虚拟机已停止"
                        : "启动失败 · " + data.getString(GuestEngineService.ERROR_TEXT));
                }
            }
        };
        try {
            if (startService(new Intent(this, GuestEngineService.class)
                    .putExtra(GuestEngineService.RECEIVER, receiver)) == null) {
                finishSession(current, "系统未找到虚拟机引擎服务");
                return;
            }
            main.postDelayed(() -> {
                if (isCurrent(current) && !receivedPreparation) {
                    finishSession(current, "引擎初始化超时 · 未收到运行目录");
                }
            }, CONNECT_TIMEOUT);
        } catch (RuntimeException error) {
            finishSession(current, "无法启动引擎 · " + error.getClass().getSimpleName());
        }
    }

    private boolean isCurrent(int current) {
        return !destroyed && current == session;
    }

    private void maintainControl(int current, File run) {
        if (!isCurrent(current)) {
            return;
        }
        try {
            boolean newConnection = qmp == null;
            if (newConnection) {
                qmp = new GuestQmp(new File(run, "qmp.sock"), 4000);
            }
            String status = qmp.command("query-status", null).getString("status");
            if ("prelaunch".equals(status)) {
                qmp.command("cont", null);
                status = qmp.command("query-status", null).getString("status");
            }
            if ("shutdown".equals(status) || "internal-error".equals(status)) {
                String message = "QEMU 已退出运行状态 · " + status;
                main.post(() -> finishSession(current, message));
                return;
            }
            boolean running = "running".equals(status);
            if (newConnection && previouslyConnected && running) {
                try {
                    qmp.resetPointer();
                } catch (GuestQmp.CommandError ignored) {
                    // A newer guest model can report that it has no active touch input.
                }
            }
            previouslyConnected = true;
            retryUntil = SystemClock.elapsedRealtime() + RECONNECT_TIMEOUT;
            presentControl(current, true, !running, running ? "QEMU TCG 运行中 · 离线来宾" : "QEMU 状态 · " + status);
        } catch (Exception error) {
            disconnectControl();
            if (SystemClock.elapsedRealtime() >= retryUntil) {
                main.post(() -> finishSession(current, "QEMU 控制连接超时 · " + explain(error)));
                return;
            }
            presentControl(current, false, paused, "正在等待 QEMU 本地控制连接…");
        }
        if (isCurrent(current)) {
            worker.schedule(() -> maintainControl(current, run), qmp == null ? 400 : 1500, TimeUnit.MILLISECONDS);
        }
    }

    private void refresh(int current, File run) {
        if (!isCurrent(current)) {
            return;
        }
        if (visible && !paused && frameQueued.compareAndSet(false, true)) {
            try {
                bootSeen = bootSeen || guestBooted(run);
                if (screenQmp == null) {
                    screenQmp = new GuestQmp(new File(run, "screen.sock"), 10000);
                }
                Bitmap frame = screenQmp.frame(new File(run, "guest.ppm"));
                boolean ready = hasVisiblePixels(frame) && (bootSeen || frame.getWidth() == 960 && frame.getHeight() == 600);
                boolean booted = bootSeen;
                main.post(() -> {
                    frameQueued.set(false);
                    showFrame(current, frame, ready, booted);
                });
            } catch (GuestQmp.CommandError error) {
                frameQueued.set(false);
                waitingForFrame(current, bootSeen);
            } catch (Exception error) {
                frameQueued.set(false);
                disconnectDisplay();
                waitingForFrame(current, bootSeen);
            }
        }
        if (isCurrent(current)) {
            displayWorker.schedule(() -> refresh(current, run), 500, TimeUnit.MILLISECONDS);
        }
    }

    private void waitingForFrame(int current, boolean booted) {
        if (booted) {
            main.post(() -> {
                if (isCurrent(current)) {
                    noteGuestBooted();
                    if (!firstFrame) {
                        progress.setText("Android 已完成启动，正在等待桌面画面…");
                    }
                }
            });
        }
    }

    private void presentControl(int current, boolean available, boolean suspended, String message) {
        main.post(() -> {
            if (isCurrent(current) && (connected != available || paused != suspended)) {
                connected = available;
                paused = suspended;
                if (!available || suspended) {
                    previousPressed = false;
                    screen.releaseInput();
                }
                updateButtons();
                notice.setText(message);
            }
        });
    }

    private static boolean hasVisiblePixels(Bitmap frame) {
        for (int y = 8; y < frame.getHeight(); y += 16) {
            for (int x = 8; x < frame.getWidth(); x += 16) {
                if ((frame.getPixel(x, y) & 0x00ffffff) != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean guestBooted(File run) {
        try (RandomAccessFile serial = new RandomAccessFile(new File(run, "serial.log"), "r")) {
            long end = serial.length();
            byte[] tail = new byte[(int) Math.min(end, 32768)];
            serial.seek(end - tail.length);
            serial.readFully(tail);
            return new String(tail, StandardCharsets.US_ASCII).contains("sys.boot_completed=1");
        } catch (IOException error) {
            return false;
        }
    }

    private void showFrame(int current, Bitmap frame, boolean visible, boolean booted) {
        if (!isCurrent(current)) {
            frame.recycle();
            return;
        }
        if (booted) {
            noteGuestBooted();
        }
        if (firstFrame || visible) {
            if (!firstFrame) {
                firstFrame = true;
                updateButtons();
            }
            progress.setVisibility(View.GONE);
            screen.setFrame(frame);
        } else {
            frame.recycle();
            if (booted) {
                progress.setText("Android 已完成启动，正在等待桌面画面…");
            }
        }
    }

    private void noteGuestBooted() {
        if (!guestBootComplete) {
            guestBootComplete = true;
            updateRegionAvailability();
        }
    }

    private void updateRegionAvailability() {
        region.setReady(connected && !paused && firstFrame, guestBootComplete);
    }

    private void finishSession(int current, String message) {
        if (!isCurrent(current)) {
            return;
        }
        session++;
        worker.execute(this::disconnectControl);
        displayWorker.execute(this::disconnectDisplay);
        active = connected = paused = syncing = false;
        firstFrame = guestBootComplete = previousPressed = false;
        region.endSession();
        screen.setFrame(null);
        updateButtons();
        notice.setText(message);
    }

    private void disconnectControl() {
        closeConnection(qmp);
        qmp = null;
    }

    private void disconnectDisplay() {
        closeConnection(screenQmp);
        screenQmp = null;
    }

    private static void closeConnection(GuestQmp connection) {
        if (connection != null) {
            try {
                connection.close();
            } catch (IOException ignored) {
                // The local engine may already have closed its end.
            }
        }
    }

    private static String explain(Exception error) {
        String message = error.getMessage();
        return message == null ? error.getClass().getSimpleName() : message;
    }

    @Override
    public void onPointer(int x, int y, boolean pressed) {
        if (!connected || paused) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (pressed == previousPressed && now - lastMoveAt < 28) {
            return;
        }
        previousPressed = pressed;
        lastMoveAt = now;
        execute(vm -> vm.pointer(x, y, pressed));
    }

    @Override
    public boolean onGuestKey(int value, boolean down) {
        String key = mapKey(value);
        if (connected && !paused && key != null) {
            execute(vm -> vm.key(key, down));
            return true;
        }
        return false;
    }

    private static String mapKey(int value) {
        if (value >= KeyEvent.KEYCODE_A && value <= KeyEvent.KEYCODE_Z) {
            return Character.toString((char) ('a' + value - KeyEvent.KEYCODE_A));
        }
        if (value >= KeyEvent.KEYCODE_0 && value <= KeyEvent.KEYCODE_9) {
            return Character.toString((char) ('0' + value - KeyEvent.KEYCODE_0));
        }
        switch (value) {
            case KeyEvent.KEYCODE_DPAD_LEFT: return "left";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "right";
            case KeyEvent.KEYCODE_DPAD_UP: return "up";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "down";
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER: return "ret";
            case KeyEvent.KEYCODE_SPACE: return "spc";
            case KeyEvent.KEYCODE_DEL: return "backspace";
            case KeyEvent.KEYCODE_TAB: return "tab";
            case KeyEvent.KEYCODE_ESCAPE: return "esc";
            default: return null;
        }
    }

    private void keyTap(String key) {
        execute(vm -> vm.tapKey(key));
    }

    private void togglePause() {
        screen.releaseInput();
        boolean next = !paused;
        int current = session;
        execute(vm -> {
            vm.command(next ? "stop" : "cont", null);
            presentControl(current, true, next, next ? "虚拟机已暂停" : "QEMU TCG 运行中 · 离线来宾");
        });
    }

    private void confirmStop() {
        new AlertDialog.Builder(this).setTitle("停止虚拟机")
            .setMessage("请先在 Android 来宾内结束正在写入的操作。")
            .setNegativeButton("取消", null)
            .setPositiveButton("停止", (dialog, which) -> flushAndStop())
            .show();
    }

    private void flushAndStop() {
        int current = session;
        if (syncing || !isCurrent(current)) return;
        if (paused) togglePause();
        syncing = true;
        updateButtons();
        notice.setText("正在等待 Android 写入磁盘…");
        region.flushBeforeStop(new ResultReceiver(main) {
            @Override protected void onReceiveResult(int code, Bundle data) {
                if (!isCurrent(current)) return;
                syncing = false;
                updateButtons();
                if (code == GuestRegion.VERIFIED) {
                    execute(vm -> vm.command("quit", null));
                } else {
                    String reason = data == null ? "来宾没有响应" : data.getString(GuestRegion.ERROR, "来宾没有响应");
                    new AlertDialog.Builder(GuestActivity.this).setTitle("尚未确认写盘")
                        .setMessage(reason + "。强制停止可能丢失来宾数据。")
                        .setNegativeButton("继续运行", null)
                        .setPositiveButton("重试", (dialog, which) -> flushAndStop())
                        .setNeutralButton("强制停止", (dialog, which) -> {
                            if (isCurrent(current)) execute(vm -> vm.command("quit", null));
                        }).show();
                }
            }
        });
    }

    private interface Command {
        void run(GuestQmp vm) throws Exception;
    }

    private void execute(Command action) {
        int current = session;
        worker.execute(() -> {
            if (isCurrent(current) && qmp != null) {
                try {
                    action.run(qmp);
                } catch (GuestQmp.CommandError error) {
                    main.post(() -> {
                        if (isCurrent(current)) {
                            notice.setText("控制命令未完成 · " + explain(error));
                        }
                    });
                } catch (Exception error) {
                    disconnectControl();
                    presentControl(current, false, paused, "QEMU 控制连接暂时断开 · 正在重连");
                }
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (connected && !paused && firstFrame) {
            keyTap("ac_back");
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onStop() {
        visible = false;
        screen.releaseInput();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        screen.setListener(null);
        destroyed = true;
        session++;
        region.destroy();
        worker.execute(this::disconnectControl);
        displayWorker.execute(this::disconnectDisplay);
        worker.shutdown();
        displayWorker.shutdown();
        super.onDestroy();
    }
}
