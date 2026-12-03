package com.oem.globaldata.app1;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;

import com.oem.globaldata.app1.databinding.ActivityDatabaseMapDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.client.WriteResult;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

/** App1 的SQLite 持久化 Map 页面：每种类型对应明确的业务 Key 与独立 Codec。 */
public final class DatabaseMapDemoActivity extends Activity {
    private static final String TAG = "DatabaseMapDemoActivity";
    private GlobalDataManager manager;
    private ActivityDatabaseMapDemoBinding binding;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        binding = ActivityDatabaseMapDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.typeSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                // 切换类型时换成该类型的可编辑样例，防止将上一类型文本误写到新 Key。
                binding.optionsInput.setText(CollectionValueInputs.sample("Map", position));
                invalid("已选择 " + CollectionValueInputs.typeName(position) + " Map");
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        binding.initialButton.setOnClickListener(v -> write(true));
        binding.updateButton.setOnClickListener(v -> write(false));
    }

    private void write(boolean initial) {
        int type = binding.typeSelector.getSelectedItemPosition();
        String input = initial ? CollectionValueInputs.sample("Map", type)
                : binding.optionsInput.getText().toString();
        try {
            // 每个分支直接使用相应的 DataKey<T>，编译器检查值与 Codec 的泛型一致。
            switch (type) {
                case 0:
                    submit(DeviceDataKeys.databaseMapStringStringDisplayOptions(BuildConfig.SYSTEM_SCOPE),
                            CollectionValueInputs.map(input, (String text) -> text), "String");
                    return;
                case 1:
                    submit(DeviceDataKeys.databaseMapStringIntModuleRetryCounts(BuildConfig.SYSTEM_SCOPE),
                            CollectionValueInputs.map(input, Integer::valueOf), "Integer");
                    return;
                case 2:
                    submit(DeviceDataKeys.databaseMapStringLongDeviceTransferTotalsBytes(BuildConfig.SYSTEM_SCOPE),
                            CollectionValueInputs.map(input, Long::valueOf), "Long");
                    return;
                case 3:
                    submit(DeviceDataKeys.databaseMapStringFloatFeatureWeightRatios(BuildConfig.SYSTEM_SCOPE),
                            CollectionValueInputs.map(input, Float::valueOf), "Float");
                    return;
                case 4:
                    submit(DeviceDataKeys.databaseMapStringDoubleSensorCalibrationOffsets(BuildConfig.SYSTEM_SCOPE),
                            CollectionValueInputs.map(input, Double::valueOf), "Double");
                    return;
                case 5:
                    submit(DeviceDataKeys.databaseMapStringBooleanModuleEnabledStates(BuildConfig.SYSTEM_SCOPE),
                            CollectionValueInputs.map(input, CollectionValueInputs::booleanValue), "Boolean");
                    return;
                default: throw new IllegalArgumentException("未知集合类型");
            }
        } catch (RuntimeException failure) {
            invalid("输入无效：" + failure.getMessage());
        }
    }

    private <T> void submit(DataKey<T> key, T value, String type) {
        // 先授予用户选中类型对应的 Key，再写入它的值。
        manager.grantData(key, DeviceDataKeys.APP2_PACKAGE, Wire.READ | Wire.OBSERVE)
                .thenCompose(ignored -> manager.put(key, value))
                .whenComplete((written, error) -> report("Map " + type,
                        written == null ? null : "present=true，revision=" + written.revision
                                + "，epoch=" + written.serviceEpoch, error));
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
