package com.oem.globaldata.app2;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app2.databinding.ActivityDatabaseBytesDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.DataListener;
import com.oem.globaldata.client.DataSnapshot;
import com.oem.globaldata.client.GlobalDataException;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DemoValueText;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

/** App2 从SQLite 持久化读取并监听原始字节；与 App1 使用同一个类型化地址。 */
public final class DatabaseBytesDemoActivity extends Activity {
    private static final String TAG = "DatabaseBytesDemoActivity";
    private GlobalDataManager manager;
    private ActivityDatabaseBytesDemoBinding binding;
    private final DataKey<byte[]> key = DeviceDataKeys.databaseBytesDiagnosticBytes(BuildConfig.SYSTEM_SCOPE);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        binding = ActivityDatabaseBytesDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.readButton.setOnClickListener(v -> readOnce());
        listen();
    }

    private void readOnce() {
        manager.read(key).whenComplete((snapshot, error) -> {
            if (error != null) error("读取字节", error);
            else showBytes("读取", snapshot);
        });
    }

    private void listen() {
        // 通知只是变化提示；SDK 重读后才把权威快照交给本回调。
        manager.observeAndRead(key, getMainExecutor(), new DataListener<byte[]>() {
            @Override public void onChanged(DataSnapshot<byte[]> snapshot) { showBytes("监听", snapshot); }
            @Override public void onResyncRequired() { message("服务重启或通知溢出，正在重读"); }
            @Override public void onError(Throwable failure) { error("监听字节", failure); }
        }).whenCompleteAsync((ignored, failure) -> {
            if (!isDestroyed() && failure != null) error("订阅", failure);
        }, getMainExecutor());
    }

    private void showBytes(String action, DataSnapshot<byte[]> snapshot) {
        message(action + "：present=" + snapshot.present + "，HEX="
                + (snapshot.present ? DemoValueText.display(snapshot.value) : "无")
                + "，revision=" + snapshot.revision + "，epoch=" + snapshot.serviceEpoch);
    }

    private void message(String value) {
        TLog.d(TAG, "status updated page=" + getClass().getSimpleName());
        onUi(() -> binding.status.setText(value));
    }

    private void error(String action, Throwable failure) {
        Throwable cause = failure;
        // Future 的包装异常可剥离，但保留 GlobalDataException 的状态码以区分系统缺失和未授权。
        while ((cause instanceof java.util.concurrent.CompletionException
                || cause instanceof java.util.concurrent.ExecutionException)
                && cause.getCause() != null) cause = cause.getCause();
        TLog.w(TAG, "failed action=" + action + " cause=" + cause.getClass().getSimpleName());
        String detail = cause.getMessage();
        String hint = "";
        if (cause instanceof GlobalDataException) {
            int code = ((GlobalDataException) cause).status;
            if (code == Wire.STORAGE_UNAVAILABLE) hint = "。请检查定制镜像中的 GlobalData 服务与 Bridge。";
            else if (code == Wire.PERMISSION_DENIED) hint = "。请在 App1 对应页授权后重新打开本页。";
            detail = "status=" + code + "，" + detail;
        }
        String message = action + "失败：" + detail + hint;
        onUi(() -> binding.status.setText(message));
    }

    private void onUi(Runnable update) {
        runOnUiThread(() -> { if (!isDestroyed()) update.run(); });
    }

    @Override public void onDestroy() {
        TLog.d(TAG, "close page=" + TAG);
        // SDK 会统一关闭本页注册的所有订阅，并释放连接和回调资源。
        manager.close();
        super.onDestroy();
    }
}
