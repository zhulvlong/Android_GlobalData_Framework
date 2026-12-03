package com.oem.globaldata.app2;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app2.databinding.ActivityEventReceiveConfigRefreshedBinding;
import com.oem.globaldata.client.EventTopic;
import com.oem.globaldata.client.GlobalDataException;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceTopics;
import com.oem.globaldata.ipc.Wire;

/** App2 在线接收 App1 的无载荷“配置已刷新”事件。 */
public final class EventReceiveConfigRefreshedActivity extends Activity {
    private static final String TAG = "EventReceiveConfigRefreshedActivity";
    private GlobalDataManager manager;
    private ActivityEventReceiveConfigRefreshedBinding binding;
    private final EventTopic topic = DeviceTopics.app1ToApp2ConfigRefreshedEvent(BuildConfig.SYSTEM_SCOPE);
    private int received;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        // XML 布局声明状态文字和按钮；由 Data Binding 直接取得控件。
        binding = ActivityEventReceiveConfigRefreshedBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        listen();
    }

    private void listen() {
        // 页面在线期间只订阅一次，manager 在页面销毁时会一起退订。
        manager.events().subscribe(topic, getMainExecutor(), event -> {
            if (!isDestroyed()) {
                message("收到 CONFIG_REFRESHED，次数=" + (++received) + "；需要配置内容时另行读取 Key");
            }
        }).whenCompleteAsync((ignored, failure) -> {
            if (isDestroyed()) return;
            if (failure != null) error("订阅", failure);
            else if (received == 0) message("订阅成功，正在等待 App1 发布事件");
        }, getMainExecutor());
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
