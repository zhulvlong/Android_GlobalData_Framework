package com.oem.globaldata.app2;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;

import com.oem.globaldata.app2.databinding.ActivityObserveDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.DataListener;
import com.oem.globaldata.client.DataSnapshot;
import com.oem.globaldata.client.GlobalDataException;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

import java.util.concurrent.CompletionException;

/** 用 App1 的内存 Boolean Key 演示只在收到变更通知后读取快照。 */
public final class ObserveDemoActivity extends Activity {
    private static final String TAG = "ObserveDemoActivity";

    private final DataKey<Boolean> key = DeviceDataKeys.memoryBooleanNotificationsEnabled(BuildConfig.SYSTEM_SCOPE);
    private GlobalDataManager manager;
    private ActivityObserveDemoBinding binding;
    private int callbackCount;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        binding = ActivityObserveDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        manager = GlobalDataSdk.connect(this);

        // 注册完成只表示服务端已开始监听。快照和回调次数由之后的 onChanged 单独更新。
        manager.observe(key, getMainExecutor(), new DataListener<Boolean>() {
            @Override public void onChanged(DataSnapshot<Boolean> snapshot) {
                if (isDestroyed()) return;
                int count = ++callbackCount;
                TLog.d(TAG, "onChanged count=" + count + " revision=" + snapshot.revision
                        + " epoch=" + snapshot.serviceEpoch);
                binding.snapshotStatus.setText("onChanged 次数：" + count
                        + "\n值：" + (snapshot.present ? snapshot.value : "尚未写入")
                        + "\nrevision：" + snapshot.revision + "\nepoch：" + snapshot.serviceEpoch);
                binding.listenerStatus.setVisibility(View.GONE);
            }

            @Override public void onResyncRequired() {
                // observe 会恢复注册，但会等下一次变更通知才读，不在这里调用 read。
                showListenerStatus("服务重启或通知溢出，可能错过更新。等待下一次变更。");
            }

            @Override public void onError(Throwable failure) {
                showListenerStatus(failureText("监听", failure));
            }
        }).whenCompleteAsync((ignored, failure) -> {
            if (isDestroyed()) return;
            if (failure == null) {
                TLog.d(TAG, "observe registered " + TLog.address(key));
                binding.registrationStatus.setText("注册成功。收到变更通知后才读取快照。");
            } else {
                binding.registrationStatus.setText(failureText("注册", failure));
            }
        }, getMainExecutor());
    }

    private void showListenerStatus(String text) {
        if (isDestroyed()) return;
        binding.listenerStatus.setText(text);
        binding.listenerStatus.setVisibility(View.VISIBLE);
    }

    private static String failureText(String action, Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        TLog.w(TAG, "failed action=" + action + " cause=" + cause.getClass().getSimpleName());
        if (cause instanceof GlobalDataException error) {
            if (error.status == Wire.PERMISSION_DENIED) return action + "失败：请在 App1 授权后重新打开本页。";
            if (error.status == Wire.STORAGE_UNAVAILABLE) return action + "失败：请检查设备上的 GlobalData 服务。";
        }
        return action + "失败：" + cause.getMessage();
    }

    @Override public void onDestroy() {
        manager.close();
        super.onDestroy();
    }
}
