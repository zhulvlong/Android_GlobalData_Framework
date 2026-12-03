package com.oem.globaldata.app2;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app2.databinding.ActivityDataAudienceDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.DataListener;
import com.oem.globaldata.client.DataSnapshot;
import com.oem.globaldata.client.GlobalDataException;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

/** App2 直接使用同一 Key 读取和监听，授权判断由系统服务完成。 */
public final class UserDataSameSignatureAppsDemoActivity extends Activity {
    private static final String TAG = "UserDataSameSignatureAppsDemoActivity";
    private GlobalDataManager manager;
    private ActivityDataAudienceDemoBinding binding;

    private final DataKey<String> key = DeviceDataKeys.fileStringUserSameSignatureAudienceDemo();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        binding = ActivityDataAudienceDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.title.setText(R.string.audience_user_same_signature_title);
        binding.address.setText(getString(R.string.audience_user_same_signature_address, key.ownerPackage, key.key));
        binding.requirements.setText(R.string.audience_user_same_signature_requirements);
        binding.status.setText("正在监听。若尚未授权，请在 App1 授权后重新打开本页。");

        binding.readButton.setOnClickListener(v -> manager.read(key)
                .whenComplete((snapshot, failure) -> {
                    if (failure != null) error("读取", failure);
                    else show("读取", snapshot);
                }));
        listen();
    }

    private void listen() {
        manager.observeAndRead(key, getMainExecutor(), new DataListener<String>() {
            @Override public void onChanged(DataSnapshot<String> snapshot) {
                show("监听", snapshot);
            }

            @Override public void onResyncRequired() {
                message("服务重启或通知溢出，正在重读");
            }

            @Override public void onError(Throwable failure) {
                error("监听", failure);
            }
        }).whenCompleteAsync((ignored, failure) -> {
            if (!isDestroyed() && failure != null) error("订阅", failure);
        }, getMainExecutor());
    }

    private void show(String action, DataSnapshot<?> snapshot) {
        TLog.d(TAG, "snapshot page=" + getClass().getSimpleName() + " action=" + action
                + " present=" + (snapshot == null ? "unknown" : snapshot.present)
                + " revision=" + (snapshot == null ? -1 : snapshot.revision)
                + " epoch=" + (snapshot == null ? "none" : snapshot.serviceEpoch));
        onUi(() -> binding.status.setText(action + "：" + (snapshot.present ? snapshot.value : "尚未写入")
                + "，revision=" + snapshot.revision));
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
