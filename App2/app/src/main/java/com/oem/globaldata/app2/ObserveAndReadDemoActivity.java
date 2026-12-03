package com.oem.globaldata.app2;

import android.app.Activity;
import android.os.Bundle;

import com.oem.globaldata.app2.databinding.ActivityObserveAndReadDemoBinding;
import com.oem.globaldata.client.DataKey;
import com.oem.globaldata.client.DataListener;
import com.oem.globaldata.client.DataSnapshot;
import com.oem.globaldata.client.GlobalDataException;
import com.oem.globaldata.client.GlobalDataManager;
import com.oem.globaldata.client.GlobalDataSdk;
import com.oem.globaldata.client.Subscription;
import com.oem.globaldata.client.TLog;
import com.oem.globaldata.contracts.DeviceDataKeys;
import com.oem.globaldata.ipc.Wire;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/** 用同一个 Key 和 listener 验证首次注册期间及注册完成后的重复调用。 */
public final class ObserveAndReadDemoActivity extends Activity {
    private static final String TAG = "ObserveAndReadDemoActivity";
    private static final Executor INLINE_CALLBACK = Runnable::run;

    private final DataKey<Boolean> key = DeviceDataKeys.memoryBooleanNotificationsEnabled(BuildConfig.SYSTEM_SCOPE);
    private final CompletableFuture<Subscription> duringInitialRead = new CompletableFuture<>();
    // 只在 SDK 串行执行的 DataListener 回调中访问。
    private boolean initialReadDelivered;

    private GlobalDataManager manager;
    private ActivityObserveAndReadDemoBinding binding;
    // 这些状态只在主线程访问。句柄用于验证身份，由 manager 负责清理。
    private Subscription originalSubscription;
    private CallbackSnapshot latest;
    private CompletableFuture<CallbackSnapshot> pendingRefresh;

    private final DataListener<Boolean> listener = new DataListener<>() {
        @Override public void onChanged(DataSnapshot<Boolean> snapshot) {
            runOnUiThread(() -> displaySnapshot(snapshot));
            if (initialReadDelivered) return;
            initialReadDelivered = true;
            // 演示用同步 Executor 让这段代码留在 SDK 的初始读取任务中。
            // onChanged 返回后首个注册 Future 才完成，此时再调用会共享同一次初始读取。
            observe().whenComplete((subscription, failure) -> {
                if (failure == null) duringInitialRead.complete(subscription);
                else duringInitialRead.completeExceptionally(failure);
            });
        }

        @Override public void onResyncRequired() {
            runOnUiThread(() -> {
                if (!isDestroyed()) binding.snapshotStatus.append("\n服务重启或通知溢出，等待重读。");
            });
        }

        @Override public void onError(Throwable failure) {
            if (!initialReadDelivered) {
                initialReadDelivered = true;
                duringInitialRead.completeExceptionally(failure);
                return;
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (pendingRefresh != null) pendingRefresh.completeExceptionally(failure);
                else binding.snapshotStatus.append("\n" + failureText("监听读取", failure));
            });
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        manager = GlobalDataSdk.connect(this);
        binding = ActivityObserveAndReadDemoBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.refreshButton.setOnClickListener(view -> refresh());
        observe().thenCompose(first -> duringInitialRead.thenApply(duplicate -> {
            verifySameHandle(first, duplicate);
            return first;
        })).whenCompleteAsync((first, failure) -> {
            if (isDestroyed()) return;
            if (failure != null) {
                binding.initialResult.setText(failureText("首次注册验证", failure));
                return;
            }
            originalSubscription = first;
            binding.initialResult.setText("首次注册期间两次调用返回同一订阅句柄。当前回调次数：" + latest.count());
            binding.refreshButton.setEnabled(true);
        }, getMainExecutor());
    }

    private CompletableFuture<Subscription> observe() {
        return manager.observeAndRead(key, INLINE_CALLBACK, listener);
    }

    private void displaySnapshot(DataSnapshot<Boolean> snapshot) {
        if (isDestroyed()) return;
        int count = latest == null ? 1 : latest.count() + 1;
        latest = new CallbackSnapshot(count, snapshot);
        binding.snapshotStatus.setText("onChanged 次数：" + count
                + "\n值：" + (snapshot.present ? snapshot.value : "尚未写入")
                + "\nrevision：" + snapshot.revision + "\nepoch：" + snapshot.serviceEpoch);
        if (pendingRefresh != null) pendingRefresh.complete(latest);
    }

    private void refresh() {
        CallbackSnapshot before = latest;
        Subscription original = originalSubscription;
        CompletableFuture<CallbackSnapshot> next = new CompletableFuture<>();
        pendingRefresh = next;
        binding.refreshButton.setEnabled(false);
        binding.refreshResult.setText("主动刷新：等待 onChanged 回调");

        // 注册 Future 可能先完成，也可能先收到快照。拿到两者后再展示这次验证结果。
        observe().thenCompose(subscription -> {
            verifySameHandle(original, subscription);
            return next;
        }).whenCompleteAsync((after, failure) -> {
            if (isDestroyed()) return;
            pendingRefresh = null;
            binding.refreshButton.setEnabled(true);
            if (failure != null) {
                binding.refreshResult.setText(failureText("主动刷新", failure));
                return;
            }
            DataSnapshot<Boolean> from = before.snapshot();
            DataSnapshot<Boolean> to = after.snapshot();
            String epochHint = Objects.equals(from.serviceEpoch, to.serviceEpoch) ? "" : "\nepoch 已变更";
            binding.refreshResult.setText("主动刷新复用同一订阅句柄"
                    + "\nonChanged 次数：" + before.count() + " → " + after.count()
                    + "\nrevision：" + from.revision + " → " + to.revision + epochHint);
        }, getMainExecutor());
    }

    private static void verifySameHandle(Subscription first, Subscription repeated) {
        if (first != repeated) throw new IllegalStateException("两次调用返回了不同的订阅句柄");
    }

    private static String failureText(String action, Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        TLog.w(TAG, "failed action=" + action + " cause=" + cause.getClass().getSimpleName());
        String detail = cause.getMessage();
        if (cause instanceof GlobalDataException error) {
            if (error.status == Wire.PERMISSION_DENIED) detail += "。请在 App1 授权后重新打开此页。";
            if (error.status == Wire.STORAGE_UNAVAILABLE) detail += "。请检查设备上的 GlobalData 服务。";
        }
        return action + "失败：" + detail;
    }

    @Override public void onDestroy() {
        manager.close();
        super.onDestroy();
        if (pendingRefresh != null) pendingRefresh.cancel(false);
    }

    private record CallbackSnapshot(int count, DataSnapshot<Boolean> snapshot) {}
}
