package com.oem.globaldata.app1;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app1.databinding.ActivityEventReceiveRefreshRequestBinding;
import com.oem.globaldata.client.EventTopic;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.contracts.DeviceTopics;
import com.oem.globaldata.ipc.Wire;

/**
 * App1 在线接收 App2 的刷新请求；消息里没有业务对象。
 */
public final class EventReceiveRefreshRequestActivity extends Activity {
    private static final String TAG = "EventReceiveRefreshRequestActivity";
    private GlobalDataManager manager;
    private ActivityEventReceiveRefreshRequestBinding binding;
    private final EventTopic topic = DeviceTopics.app2ToApp1ConfigRefreshRequestEvent(BuildConfig.SYSTEM_SCOPE);
    private int received;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        // XML 布局声明状态文字和按钮；由 Data Binding 直接取得控件。
        binding = ActivityEventReceiveRefreshRequestBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.grantButton.setOnClickListener(v ->
                manager.grantEvent(topic, DeviceDataKeys.APP2_PACKAGE, Wire.PUBLISH)
                        .whenComplete((ignored, failure) -> report("授权发布", "已授权", failure)));
        listen();
    }

    private void listen() {
        // 页面在线期间只订阅一次，manager 在页面销毁时会一起退订。
        manager.events().subscribe(topic, getMainExecutor(), event -> {
            if (!isDestroyed()) report("收到刷新请求", "次数=" + (++received), null);
        }).whenCompleteAsync((ignored, failure) -> {
            if (isDestroyed()) return;
            if (failure != null) report("订阅刷新请求", null, failure);
            else if (received == 0) report("订阅刷新请求", "正在接收", null);
        }, getMainExecutor());
    }

    /** Future 完成后回主线程更新视图，页面销毁后忽略结果。 */
    private void report(String action, Object result, Throwable error) {
        if (error == null) TLog.d(TAG, "complete page=" + getClass().getSimpleName()
                + " action=" + action + " resultType=" + (result == null ? "none" : result.getClass().getSimpleName()));
        else TLog.w(TAG, "failed action=" + action + " type=" + error.getClass().getSimpleName());
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            binding.status.setText(error == null ? action + "成功：" + result
                    : action + "失败：" + cause(error).getMessage());
        });
    }

    private static Throwable cause(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        return error;
    }

    @Override public void onDestroy() {
        TLog.d(TAG, "close page=" + TAG);
        // SDK 会统一关闭本页注册的所有订阅，并释放连接和回调资源。
        manager.close();
        super.onDestroy();
    }
}
