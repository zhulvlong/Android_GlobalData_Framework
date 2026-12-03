package com.oem.globaldata.app2;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app2.databinding.ActivityEventSendRefreshRequestBinding;
import com.oem.globaldata.client.EventTopic;
import com.oem.globaldata.client.GlobalDataException;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceTopics;
import com.oem.globaldata.ipc.Wire;

/** App2 向 App1 发送无载荷刷新请求。 */
public final class EventSendRefreshRequestActivity extends Activity {
    private static final String TAG = "EventSendRefreshRequestActivity";
    private GlobalDataManager manager;
    private ActivityEventSendRefreshRequestBinding binding;
    private final EventTopic topic = DeviceTopics.app2ToApp1ConfigRefreshRequestEvent(BuildConfig.SYSTEM_SCOPE);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        // XML 布局声明状态文字和按钮；由 Data Binding 直接取得控件。
        binding = ActivityEventSendRefreshRequestBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.sendButton.setOnClickListener(v -> {
            // 真实 Binder UID 必须具有此完整 topic 的 PUBLISH 权限。
            manager.events().post(topic)
                    .whenComplete((ignored, failure) ->
                            report("发送刷新请求", failure == null ? "已提交" : null, failure));
        });
    }

    private void message(String value) {
        TLog.d(TAG, "status updated page=" + getClass().getSimpleName());
        onUi(() -> binding.status.setText(value));
    }

    private void report(String action, Object result, Throwable failure) {
        if (failure == null) TLog.d(TAG, "complete action=" + action
                + " resultType=" + (result == null ? "none" : result.getClass().getSimpleName()));
        if (failure != null) error(action, failure);
        else message(action + "成功：" + result);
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
        manager.close();
        super.onDestroy();
    }
}
