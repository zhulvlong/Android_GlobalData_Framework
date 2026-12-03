package com.oem.globaldata.app1;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app1.databinding.ActivityEventSendConfigRefreshedBinding;
import com.oem.globaldata.client.EventTopic;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.contracts.DeviceTopics;
import com.oem.globaldata.ipc.Wire;

/** App1 发布“配置已刷新”；本事件只携带 topic，不传递配置对象。 */
public final class EventSendConfigRefreshedActivity extends Activity {
    private static final String TAG = "EventSendConfigRefreshedActivity";
    private GlobalDataManager manager;
    private ActivityEventSendConfigRefreshedBinding binding;
    private final EventTopic topic = DeviceTopics.app1ToApp2ConfigRefreshedEvent(BuildConfig.SYSTEM_SCOPE);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        // XML 布局声明状态文字和按钮；由 Data Binding 直接取得控件。
        binding = ActivityEventSendConfigRefreshedBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.grantButton.setOnClickListener(v ->
                manager.grantEvent(topic, DeviceDataKeys.APP2_PACKAGE, Wire.SUBSCRIBE)
                        .whenComplete((ignored, failure) -> report("授权订阅", "已授权", failure)));
        binding.sendButton.setOnClickListener(v -> {
            // post 的成功只表示服务端接受事件，不保证每个订阅者已经收到。
            manager.events().post(topic)
                    .whenComplete((ignored, failure) -> report("发送无载荷事件", "已提交", failure));
        });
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
        manager.close();
        super.onDestroy();
    }
}
