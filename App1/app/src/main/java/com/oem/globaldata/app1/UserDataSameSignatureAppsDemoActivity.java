package com.oem.globaldata.app1;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app1.databinding.ActivityDataAudienceDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

import java.time.Instant;

/** 演示 owner 对一条公开示例数据声明、使用和撤销范围授权。 */
public final class UserDataSameSignatureAppsDemoActivity extends Activity {
    private static final String TAG = "UserDataSameSignatureAppsDemoActivity";
    private GlobalDataManager manager;
    private ActivityDataAudienceDemoBinding binding;
    private static final int READER_RIGHTS = Wire.READ | Wire.OBSERVE;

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
        binding.status.setText("先授权，再写入新示例值。");

        binding.grantButton.setOnClickListener(v -> manager.grantUserDataSameSignatureApps(key, READER_RIGHTS)
                .whenComplete((ignored, failure) ->
                        report("授权", "规则已生效，可随后安装符合条件的 App2", failure)));
        binding.writeButton.setOnClickListener(v -> writeSample());
        binding.revokeButton.setOnClickListener(v -> manager.revokeUserDataSameSignatureApps(key, READER_RIGHTS)
                .whenComplete((ignored, failure) -> report("撤权",
                        "本案例的读取和监听权限已撤销，可继续写入验证 App2", failure)));
    }

    private void writeSample() {
        String value = "范围授权示例 · " + Instant.now();
        // 撤权后 owner 仍可写入。将写入和授权分开，才能验证 App2 停止收到通知。
        manager.put(key, value).whenComplete((written, failure) ->
                report("写入", written == null ? null : value + "，revision=" + written.revision, failure));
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
