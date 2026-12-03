package com.oem.globaldata.app1;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app1.databinding.ActivityDatabaseObjectDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceConfig;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

/** App1 写入 SQLite 持久化 · DeviceConfig 对象。 */
public final class DatabaseObjectDemoActivity extends Activity {
    private static final String TAG = "DatabaseObjectDemoActivity";
    private GlobalDataManager manager;
    private ActivityDatabaseObjectDemoBinding binding;
    /** App1/App2 从同一 Contracts AAR 取得完全相同的数据地址。 */
    private final DataKey<DeviceConfig> key = DeviceDataKeys.databaseObjectDeviceConfig(BuildConfig.SYSTEM_SCOPE);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        // XML 中声明所有控件；生成的 binding 字段替代手工查找 ID。
        binding = ActivityDatabaseObjectDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.initialButton.setOnClickListener(v ->
                write(new DeviceConfig(1001, "App1 示例设备", true, "demo")));
        binding.updateButton.setOnClickListener(v -> writeInput());
    }

    private void writeInput() {
        try {
            int id = Integer.parseInt(binding.idInput.getText().toString().trim());
            write(new DeviceConfig(id, binding.nameInput.getText().toString(),
                    binding.enabledInput.isChecked(), binding.groupInput.getText().toString()));
        } catch (NumberFormatException error) { invalid("设备编号必须是有效整数"); }
    }

    private void write(DeviceConfig value) {
        // DeviceConfigCodec 在 SDK 侧处理 JSON；服务端不加载 DeviceConfig 类。
        manager.grantData(key, DeviceDataKeys.APP2_PACKAGE, Wire.READ | Wire.OBSERVE)
                .thenCompose(ignored -> manager.put(key, value))
                .whenComplete((written, error) ->
                        report("写入设备配置", written == null ? null : "revision=" + written.revision, error));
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

    private void invalid(String message) {
        TLog.d(TAG, "input rejected page=" + getClass().getSimpleName());
        binding.status.setText(message);
    }

    @Override public void onDestroy() {
        TLog.d(TAG, "close page=" + TAG);
        manager.close();
        super.onDestroy();
    }
}
