package dev.pocketvm.phase0;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.ResultReceiver;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public final class ProbeActivity extends Activity {
    private int generation;
    private Button run;
    private TextView output;
    private Handler handler;

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(padding + insets.getSystemWindowInsetLeft(),
                padding + insets.getSystemWindowInsetTop(), padding + insets.getSystemWindowInsetRight(),
                padding + insets.getSystemWindowInsetBottom());
            return insets;
        });

        run = new Button(this);
        run.setText("运行离线 ARM64 探针");
        content.addView(run);

        output = new TextView(this);
        output.setText("运行后显示 QEMU、Guest 串口与 QMP 的实际结果。");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(output);
        content.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(content);

        handler = new Handler(getMainLooper());
        run.setOnClickListener(view -> runProbe(null));
    }

    void runProbe(ResultReceiver observer) {
        int attempt = ++generation;
        run.setEnabled(false);
        output.setText("正在启动 QEMU…\n");
        Runnable watchdog = () -> {
            if (attempt == generation) {
                generation++;
                reportFailure(observer, "FAIL 未收到引擎最终结果，请检查设备日志。");
            }
        };
        ResultReceiver reporter = new ResultReceiver(handler) {
            @Override
            protected void onReceiveResult(int code, Bundle data) {
                if (attempt != generation) {
                    return;
                }
                output.append(data.getString(EngineProbeService.MESSAGE) + "\n");
                if (code != EngineProbeService.PROGRESS) {
                    handler.removeCallbacks(watchdog);
                    run.setEnabled(true);
                }
                if (observer != null) {
                    observer.send(code, data);
                }
            }
        };
        Intent request = new Intent(this, EngineProbeService.class);
        request.putExtra(EngineProbeService.REPORTER, reporter);
        try {
            if (startService(request) == null) {
                reportFailure(observer, "FAIL 系统未找到探针服务");
                return;
            }
            handler.postDelayed(watchdog, 40000);
        } catch (RuntimeException error) {
            reportFailure(observer, "FAIL 启动服务 " + error.getClass().getSimpleName());
        }
    }

    private void reportFailure(ResultReceiver observer, String failure) {
        output.append(failure + "\n");
        run.setEnabled(true);
        if (observer != null) {
            Bundle data = new Bundle();
            data.putString(EngineProbeService.MESSAGE, failure);
            observer.send(EngineProbeService.FAIL, data);
        }
    }
}
