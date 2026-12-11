package dev.pocketvm.phase0;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.ResultReceiver;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class ProbeInstrumentation extends Instrumentation {
    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        Intent launch = new Intent(getTargetContext(), ProbeActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ProbeActivity activity = (ProbeActivity) startActivitySync(launch);
        CountDownLatch result = new CountDownLatch(1);
        AtomicInteger status = new AtomicInteger(EngineProbeService.FAIL);
        ResultReceiver observer = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int code, Bundle data) {
                Bundle progress = new Bundle();
                progress.putString("stream", data.getString(EngineProbeService.MESSAGE) + "\n");
                sendStatus(code, progress);
                if (code != EngineProbeService.PROGRESS) {
                    status.set(code);
                    result.countDown();
                }
            }
        };
        runOnMainSync(() -> activity.runProbe(observer));
        Bundle summary = new Bundle();
        try {
            boolean success = result.await(45, TimeUnit.SECONDS)
                && status.get() == EngineProbeService.PASS;
            summary.putString("stream", success ? "PocketVM Phase 0 PASS\n" : "PocketVM Phase 0 FAIL\n");
            finish(success ? Activity.RESULT_OK : Activity.RESULT_CANCELED, summary);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            summary.putString("stream", "PocketVM Phase 0 interrupted\n");
            finish(Activity.RESULT_CANCELED, summary);
        }
    }
}
