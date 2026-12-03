package com.oem.globaldata.app2;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;

import com.oem.globaldata.app2.databinding.ActivityDatabaseMapDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.DataListener;
import com.oem.globaldata.client.DataSnapshot;
import com.oem.globaldata.client.GlobalDataException;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

import java.util.List;

/** App2 的SQLite 持久化 Map 页面：六种类型分别读取和监听各自的 Key。 */
public final class DatabaseMapDemoActivity extends Activity {
    private static final String TAG = "DatabaseMapDemoActivity";
    private GlobalDataManager manager;
    private ActivityDatabaseMapDemoBinding binding;

    private final List<DataKey<?>> keys = List.of(
            DeviceDataKeys.databaseMapStringStringDisplayOptions(BuildConfig.SYSTEM_SCOPE),
            DeviceDataKeys.databaseMapStringIntModuleRetryCounts(BuildConfig.SYSTEM_SCOPE),
            DeviceDataKeys.databaseMapStringLongDeviceTransferTotalsBytes(BuildConfig.SYSTEM_SCOPE),
            DeviceDataKeys.databaseMapStringFloatFeatureWeightRatios(BuildConfig.SYSTEM_SCOPE),
            DeviceDataKeys.databaseMapStringDoubleSensorCalibrationOffsets(BuildConfig.SYSTEM_SCOPE),
            DeviceDataKeys.databaseMapStringBooleanModuleEnabledStates(BuildConfig.SYSTEM_SCOPE));
    /** 每个类型单独缓存最近的显示状态，切换时立即显示该类型已有的结果。 */
    private final String[] latestStatus = new String[keys.size()];

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TLog.d(TAG, "open page=" + TAG);
        manager = GlobalDataSdk.connect(this);
        binding = ActivityDatabaseMapDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.typeSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                showSelectedStatus(position);
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        binding.readButton.setOnClickListener(v -> readOnce());

        // 如果页面从创建起就要同时监听 A、B，在 onCreate 分别调用
        // manager.observeAndRead(A, ...) 和 manager.observeAndRead(B, ...)。
        // 两路各自接收回调，onDestroy 只需调用一次 manager.close()。本页同样为六个 Key 各注册一次。
        for (int position = 0; position < keys.size(); position++) {
            observeKey(position, keys.get(position));
        }
    }

    private void readOnce() {
        int position = binding.typeSelector.getSelectedItemPosition();
        if (position < 0) return;
        manager.read(keys.get(position)).whenCompleteAsync((snapshot, failure) -> {
            if (isDestroyed()) return;
            if (failure == null) updateStatus(position, snapshotText(position, "读取", snapshot));
            else updateStatus(position, failureMessage("Map读取", failure));
        }, getMainExecutor());
    }

    private <T> void observeKey(int position, DataKey<T> key) {
        manager.observeAndRead(key, getMainExecutor(), new DataListener<T>() {
            @Override public void onChanged(DataSnapshot<T> snapshot) {
                updateStatus(position, snapshotText(position, "监听", snapshot));
            }

            @Override public void onResyncRequired() {
                updateStatus(position, "服务重启或通知溢出，正在重读");
            }

            @Override public void onError(Throwable failure) {
                if (!isDestroyed()) updateStatus(position, failureMessage("Map监听", failure));
            }
        }).whenCompleteAsync((ignored, failure) -> {
            if (!isDestroyed() && failure != null) {
                updateStatus(position, failureMessage("Map订阅", failure));
            }
        }, getMainExecutor());
    }

    private void updateStatus(int position, String text) {
        // 回调和选择器都在主线程，按注册时的类型索引保存，避免后台类型覆盖当前界面。
        if (isDestroyed()) return;
        latestStatus[position] = text;
        if (position == binding.typeSelector.getSelectedItemPosition()) showSelectedStatus(position);
    }

    private void showSelectedStatus(int position) {
        String text = latestStatus[position];
        binding.status.setText(text == null ? "正在等待 " + binding.typeSelector.getItemAtPosition(position)
                + " Map 的初始快照" : text);
    }

    private String snapshotText(int position, String action, DataSnapshot<?> snapshot) {
        return "Map " + binding.typeSelector.getItemAtPosition(position) + " " + action
                + "：present=" + snapshot.present + "，值="
                + (snapshot.present ? snapshot.value : "尚未写入")
                + "，revision=" + snapshot.revision + "，epoch=" + snapshot.serviceEpoch;
    }

    private String failureMessage(String action, Throwable failure) {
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
        return action + "失败：" + detail + hint;
    }

    @Override public void onDestroy() {
        TLog.d(TAG, "close page=" + TAG);
        // SDK 会统一关闭本页注册的所有订阅，并释放连接和回调资源。
        manager.close();
        super.onDestroy();
    }
}
