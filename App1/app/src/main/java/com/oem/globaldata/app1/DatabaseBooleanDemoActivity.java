package com.oem.globaldata.app1;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app1.databinding.ActivityDatabaseBooleanDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

/** App1 写入 SQLite 持久化 · boolean 通知开关。 */
public final class DatabaseBooleanDemoActivity extends Activity {
    private static final String TAG = "DatabaseBooleanDemoActivity";
    private GlobalDataManager manager;
    private ActivityDatabaseBooleanDemoBinding binding;
    /** App1/App2 从同一 Contracts AAR 取得完全相同的数据地址。 */
    private final DataKey<Boolean> key = DeviceDataKeys.databaseBooleanNotificationsEnabled(BuildConfig.SYSTEM_SCOPE);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        // XML 中声明所有控件；生成的 binding 字段替代手工查找 ID。
        binding = ActivityDatabaseBooleanDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.initialButton.setOnClickListener(v -> write(true));
        binding.updateButton.setOnClickListener(v -> write(binding.enabledInput.isChecked()));
    }

    private void write(boolean enabled) {
        // App2 需要 READ 读取值，还需要 OBSERVE 接收变化提示。
        manager.grantData(key, DeviceDataKeys.APP2_PACKAGE, Wire.READ | Wire.OBSERVE)
                .thenCompose(ignored -> manager.put(key, enabled))
                .whenComplete((written, error) ->
                        report("写入通知开关", written == null ? null : "revision=" + written.revision, error));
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
