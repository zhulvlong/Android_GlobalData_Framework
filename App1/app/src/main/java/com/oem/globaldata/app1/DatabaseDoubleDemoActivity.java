package com.oem.globaldata.app1;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app1.databinding.ActivityDatabaseDoubleDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

/** App1 演示数据库持久化中的 double 传感器温度（°C）：授权 App2 后写入和修改。 */
public final class DatabaseDoubleDemoActivity extends Activity {
    private static final String TAG = "DatabaseDoubleDemoActivity";
    private GlobalDataManager manager;
    private ActivityDatabaseDoubleDemoBinding binding;
    /** 与 App2 共用同一业务地址，Codec 在 Contracts 中固定。 */
    private final DataKey<Double> key =
            DeviceDataKeys.databaseDoubleSensorTemperatureCelsius(BuildConfig.SYSTEM_SCOPE);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        // 控件全部定义在 XML，通过 Data Binding 取得强类型字段。
        binding = ActivityDatabaseDoubleDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.initialButton.setOnClickListener(v -> write(23.625d));
        binding.updateButton.setOnClickListener(v -> writeInput());
    }

    private void writeInput() {
        try {
            // parseFloat/parseDouble 接受普通小数及 NaN、Infinity；输入按 IEEE 754 编码。
            write(Double.parseDouble(binding.valueInput.getText().toString().trim()));
        } catch (NumberFormatException error) {
            invalid("请输入有效的 double 数值");
        }
    }

    private void write(double value) {
        // 为 App2 授予当前 Key 的 READ 与 OBSERVE，以便读取并监听该值。
        manager.grantData(key, DeviceDataKeys.APP2_PACKAGE, Wire.READ | Wire.OBSERVE)
                .thenCompose(ignored -> manager.put(key, value))
                .whenComplete((written, error) -> report("写入传感器温度（°C）",
                        written == null ? null : "值=" + value + "，revision=" + written.revision,
                        error));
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
