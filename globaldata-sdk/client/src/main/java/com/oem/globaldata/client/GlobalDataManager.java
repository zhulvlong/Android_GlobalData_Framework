package com.oem.globaldata.client;

import android.globaldata.GlobalDataBridge;
import android.content.Context;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import com.oem.globaldata.ipc.IDataObserver;
import com.oem.globaldata.ipc.IEventListener;
import com.oem.globaldata.ipc.IGlobalDataTransport;
import com.oem.globaldata.ipc.Wire;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * App 侧类型化客户端。每个 manager 独立维护串行 I/O 队列、Binder 连接和订阅列表；
 * 服务端按真实 UID 校验所有请求，客户端地址字段不能代替身份认证。
 * 异步 API 返回 Future，阻塞 API 只能在非主线程使用；用毕需 {@link #close()}。
 */
public final class GlobalDataManager implements AutoCloseable {
    private static final String TAG = "GlobalDataManager";

    /** 只保留 Application Context，避免异步订阅延长 Activity 生命周期。 */
    private final Context context;
    /** 同一 manager 的读写、授权和初始订阅按提交顺序执行。 */
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /** Binder 死亡后按间隔排入重连任务。 */
    private final ScheduledExecutorService reconnect = Executors.newSingleThreadScheduledExecutor();
    /** 存活的订阅集合，供死亡通知、重连与关闭时遍历。 */
    private final List<BaseSub> subscriptions = new CopyOnWriteArrayList<>();
    /** 协调去重、退订入队和关闭。持锁时不执行 Binder 或调用业务回调。 */
    private final Object subscriptionLock = new Object();
    private final Map<DataObserveIdentity, DataSub<?>> dataSubscriptions = new HashMap<>();
    private final DataObservationSource dataObservationSource;
    /** 已验证 capability 的 Binder 代理；volatile 保证跨线程可见。 */
    private volatile IGlobalDataTransport remote;
    /** 关闭后不再连接或安排重试。 */
    private volatile boolean closed;
    /** 由 subscriptionLock 保护，最多保留一个定时器和一条在途重连任务。 */
    private ScheduledFuture<?> retryTask;
    private boolean retryQueued;
    private long reconnectGeneration;
    /** 服务进程退出时使连接与旧订阅 ID 失效。 */
    private final IBinder.DeathRecipient death = this::onDeath;

    /** 仅由 GlobalDataSdk.connect 建立，传入的是 Application Context。 */
    GlobalDataManager(Context context) { this(context, null); }

    /** 用于替换数据订阅的 Binder 边界，JVM 测试可控制注册、读回和断线顺序。 */
    GlobalDataManager(Context context, DataObservationSource source) {
        this.context = context;
        this.dataObservationSource = source == null ? new BinderDataObservationSource() : source;
    }

    interface DataObservationSource {
        DataObservationConnection connect();
        <T> DataSnapshot<T> read(DataKey<T> key);
    }

    interface DataObservationConnection {
        Object identity();
        long subscribe(DataKey<?> key, Runnable changed, Consumer<String> resync);
        void unsubscribe(long id);
    }

    private final class BinderDataObservationSource implements DataObservationSource {
        @Override public DataObservationConnection connect() {
            IGlobalDataTransport transport = transport();
            return new DataObservationConnection() {
                @Override public Object identity() { return transport.asBinder(); }

                @Override public long subscribe(DataKey<?> key, Runnable changed, Consumer<String> resync) {
                    IDataObserver observer = new IDataObserver.Stub() {
                        @Override public void onDataChanged(Bundle event) { changed.run(); }
                        @Override public void onResyncRequired(String epoch) { resync.accept(epoch); }
                    };
                    try { return transport.subscribeData(key.wire(), observer); }
                    catch (RemoteException e) { throw failed(e); }
                }

                @Override public void unsubscribe(long id) {
                    try { transport.unsubscribeData(id); } catch (RemoteException ignored) {}
                }
            };
        }

        @Override public <T> DataSnapshot<T> read(DataKey<T> key) { return readBlocking(key); }
    }

    /** 阻止同步 Binder I/O 占用主线程，避免界面卡顿或 ANR。 */
    private static void background() {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("GlobalData blocking call on main thread");
    }
    /** 首次使用或重连时获取 Bridge 的 Binder，先验证协议能力再缓存代理。 */
    private synchronized IGlobalDataTransport transport() {
        if (closed) throw new IllegalStateException("closed");
        // 仅复用仍活着的 Binder；新连接必须重新核对 capability。
        if (remote != null && remote.asBinder().isBinderAlive()) return remote;
        TLog.d(TAG, "binder connect start");
        IBinder binder;
        // 未刷入定制镜像时可能缺少 Bridge 类，统一映射为服务不可用。
        try { binder = GlobalDataBridge.getTransportBinder(); }
        catch (LinkageError e) { binder = null; }
        if (binder == null) {
            TLog.e(TAG, "binder unavailable");
            throw new GlobalDataException(Wire.STORAGE_UNAVAILABLE,
                    "GlobalData Bridge unavailable; install the custom system image");
        }
        IGlobalDataTransport candidate = IGlobalDataTransport.Stub.asInterface(binder);
        try {
            // 版本和完整功能位不满足要求时立即拒绝，避免在旧服务上执行错误语义。
            Bundle caps = candidate.getCapabilities();
            check(caps);
            if (caps.getInt(Wire.MAJOR) != Wire.PROTOCOL_MAJOR)
                throw new GlobalDataException(Wire.UNSUPPORTED, "protocol major mismatch");
            if (caps.getInt(Wire.MINOR) < Wire.PROTOCOL_MINOR)
                throw new GlobalDataException(Wire.UNSUPPORTED, "server protocol minor too old");
            if (caps.getInt(Wire.MAX_BYTES) < 1)
                throw new GlobalDataException(Wire.UNSUPPORTED, "invalid server capabilities");
            if ((caps.getLong(Wire.FEATURES) & Wire.ALL_FEATURES) != Wire.ALL_FEATURES)
                throw new GlobalDataException(Wire.UNSUPPORTED, "required capability missing");
            TLog.d(TAG, "capabilities major=" + caps.getInt(Wire.MAJOR)
                    + " minor=" + caps.getInt(Wire.MINOR) + " maxBytes=" + caps.getInt(Wire.MAX_BYTES)
                    + " features=" + caps.getLong(Wire.FEATURES));
        } catch (RemoteException e) { throw failed(e); }
        // 先登记死亡通知，再让其他线程看到此代理。
        try { binder.linkToDeath(death, 0); }
        catch (RemoteException e) { throw failed(e); }
        remote = candidate;
        TLog.i(TAG, "binder connected");
        return candidate;
    }
    /** 将服务端非 OK 的 Bundle 统一变成带状态码的异常。 */
    private static void check(Bundle result) {
        if (result == null) {
            TLog.e(TAG, "null binder response");
            throw new GlobalDataException(Wire.STORAGE_UNAVAILABLE, "null response");
        }
        // 缺少 status 本身是异常响应，不能误判为成功。
        int status = result.getInt(Wire.STATUS, Wire.BAD_REQUEST);
        if (status != Wire.OK) {
            if (status == Wire.CONFLICT || status == Wire.NOT_FOUND) TLog.d(TAG, "status=" + status);
            else if (status == Wire.PERMISSION_DENIED || status == Wire.LOCKED) TLog.w(TAG, "status=" + status);
            else TLog.e(TAG, "status=" + status);
            throw new GlobalDataException(status, "GlobalData status " + status);
        }
    }
    /** 保留 Binder 异常链并统一映射为 STORAGE_UNAVAILABLE。 */
    private static GlobalDataException failed(RemoteException e) {
        TLog.e(TAG, "binder failure type=" + e.getClass().getSimpleName());
        return new GlobalDataException(Wire.STORAGE_UNAVAILABLE, "Binder transport failed", e);
    }
    /** Binder 死亡可能发生在任意 Binder 线程，旧订阅 ID 已不能继续使用。 */
    void onDeath() {
        TLog.w(TAG, "binder died subscriptions=" + subscriptions.size());
        synchronized (this) {
            if (closed) return;
            remote = null;
        }
        synchronized (subscriptionLock) {
            if (closed) return;
            ++reconnectGeneration;
            if (retryTask == null) {
                TLog.d(TAG, "reconnect scheduled");
                retryTask = reconnect.scheduleWithFixedDelay(this::queueReconnect, 1, 2, TimeUnit.SECONDS);
            }
        }
        for (BaseSub sub : subscriptions) sub.resync();
    }
    /** 和首次注册、退订排入同一个队列，防止停用期间仍在进行第二次 Binder 注册。 */
    private void queueReconnect() {
        synchronized (subscriptionLock) {
            if (closed || retryQueued || retryTask == null) return;
            retryQueued = true;
            io.execute(this::restoreSubscriptions);
        }
    }

    private void restoreSubscriptions() {
        long generation;
        synchronized (subscriptionLock) { generation = reconnectGeneration; }
        try {
            if (closed) return;
            DataObservationConnection connection = dataObservationSource.connect();
            TLog.d(TAG, "reconnect transport ready subscriptions=" + subscriptions.size());
            for (BaseSub sub : subscriptions) {
                // 尚未完成首次注册的订阅由它自己的队列任务处理。
                if (sub.stopped || sub.registration == null) continue;
                try {
                    if (sub instanceof DataSub<?> data) {
                        data.register(connection);
                        if (data.readOnResync) data.refresh();
                    } else {
                        ((EventSub) sub).register(transport());
                    }
                } catch (GlobalDataException e) {
                    if (e.status != Wire.PERMISSION_DENIED) throw e;
                    // 先移出索引，业务收到终止错误后即可重新发起注册。
                    if (sub.stop()) sub.notifyFailure(e);
                }
            }
            synchronized (subscriptionLock) {
                // 这次恢复期间若又收到一次死亡通知，由下一次定时任务继续恢复。
                if (retryTask != null && generation == reconnectGeneration) {
                    retryTask.cancel(false); retryTask = null;
                }
            }
            TLog.i(TAG, "reconnect complete");
        } catch (RuntimeException failure) {
            TLog.d(TAG, "reconnect pending cause=" + failure.getClass().getSimpleName());
        } finally {
            synchronized (subscriptionLock) { retryQueued = false; }
        }
    }

    /**
     * 在本 manager 的 I/O 队列读取并用 Key 的 Codec 解码。
     * @param key 完整的类型化数据地址
     * @return 异步快照；不存在时正常返回 present=false
     */
    public <T> CompletableFuture<DataSnapshot<T>> read(DataKey<T> key) {
        return CompletableFuture.supplyAsync(() -> readBlocking(key), io);
    }
    /**
     * 同步读取；只允许后台线程，调用方需自行安排生命周期和异常处理。
     * @param key 完整的类型化数据地址
     * @return 存在或不存在的当前快照
     * @throws IllegalStateException 在主线程调用
     */
    public <T> DataSnapshot<T> readBlocking(DataKey<T> key) {
        background();
        long started = System.nanoTime();
        TLog.d(TAG, "read request " + TLog.address(key));
        try {
            Bundle result = transport().read(key.wire());
            if (result == null) throw new GlobalDataException(Wire.STORAGE_UNAVAILABLE, "null response");
            // 不存在是正常数据状态，保留服务端返回的版本高水位供 CAS 使用。
            if (result.getInt(Wire.STATUS, Wire.BAD_REQUEST) != Wire.NOT_FOUND) check(result);
            boolean present = result.getBoolean(Wire.PRESENT);
            T value = null;
            if (present) {
                Bundle encoded = result.getBundle(Wire.VALUE);
                // schema 不同就拒绝解码，不能把同一 Key 的其他业务格式硬转成 T。
                if (encoded == null || !key.codec.schemaId().equals(encoded.getString(Wire.SCHEMA_ID)))
                    throw new GlobalDataException(Wire.UNSUPPORTED, "schema mismatch");
                value = key.codec.decode(encoded.getByteArray(Wire.PAYLOAD),
                        encoded.getInt(Wire.SCHEMA_VERSION));
            }
            // 即使值不存在，revision 和 epoch 仍描述本次读取的服务端状态。
            DataSnapshot<T> snapshot = new DataSnapshot<>(present, value, result.getLong(Wire.REVISION),
                    result.getString(Wire.EPOCH));
            TLog.d(TAG, "read result " + TLog.address(key) + " present=" + present
                    + " revision=" + snapshot.revision + " epoch=" + snapshot.serviceEpoch
                    + " ms=" + ((System.nanoTime() - started) / 1_000_000L));
            return snapshot;
        // 传输失败先使旧连接失效，再交给业务处理本次失败。
        } catch (RemoteException e) { onDeath(); throw failed(e); }
        catch (GlobalDataException e) {
            TLog.d(TAG, "read rejected " + TLog.address(key) + " status=" + e.status);
            throw e;
        }
        catch (Exception e) {
            TLog.e(TAG, "read decode failure type=" + e.getClass().getSimpleName());
            throw new GlobalDataException(Wire.BAD_REQUEST, "decode failed", e);
        }
    }
    /**
     * 异步 upsert：Key 不存在时创建，已存在时覆盖。
     * @param key 数据地址
     * @param value 非 null 值；删除请使用 remove
     * @return 写入完成后的 revision 和服务 epoch
     */
    public <T> CompletableFuture<WriteResult> put(DataKey<T> key, T value) {
        return CompletableFuture.supplyAsync(() -> putBlocking(key, value), io);
    }
    /**
     * 与 put 相同的同步版本，只能在后台线程使用。
     * @param key 数据地址
     * @param value 非 null 值
     * @return 写入结果
     * @throws IllegalStateException 在主线程调用
     */
    public <T> WriteResult putBlocking(DataKey<T> key, T value) {
        return writeBlocking(key, value, Wire.UPSERT, -1, null);
    }
    /**
     * 只在 Key 当前不存在时写入，已存在则异常完成并给出 CONFLICT。
     * @param key 数据地址
     * @param value 非 null 待写值
     * @return 创建后的版本结果
     */
    public <T> CompletableFuture<WriteResult> putIfAbsent(DataKey<T> key, T value) {
        return CompletableFuture.supplyAsync(() -> writeBlocking(key, value, Wire.IF_ABSENT, -1, null), io);
    }
    /**
     * CAS 写入：服务端同时比较预期 revision 和服务 epoch，防止旧值覆盖新值。
     * @param key 与 expected 对应的同一个数据地址
     * @param value 非 null 新值
     * @param expected 先前 read 获得的快照，不能手写旧版本号代替
     * @return 条件成立时的写入结果；冲突时 Future 以 CONFLICT 异常完成
     */
    public <T> CompletableFuture<WriteResult> putIfRevision(
            DataKey<T> key, T value, DataSnapshot<?> expected) {
        // 快照没有 epoch 时，服务重启后的旧 revision 可能与新版本偶然相同。
        if (expected == null || expected.serviceEpoch == null)
            throw new IllegalArgumentException("CAS requires a snapshot with service epoch");
        return CompletableFuture.supplyAsync(() -> writeBlocking(key, value, Wire.IF_REVISION,
                expected.revision, expected.serviceEpoch), io);
    }
    /** 将三种写模式汇合为编码、服务调用与结果解析的统一后台路径。 */
    private <T> WriteResult writeBlocking(DataKey<T> key, T value, int mode,
            long revision, String expectedEpoch) {
        background();
        long started = System.nanoTime();
        TLog.d(TAG, "write request " + TLog.address(key) + " mode=" + mode
                + " expectedRevision=" + revision + " expectedEpoch=" + expectedEpoch);
        // null 不表示删除，避免 Codec 和服务端对“空值”产生不同解释。
        if (value == null) throw new IllegalArgumentException("null values are not supported; remove the key");
        try {
            byte[] bytes = key.codec.encode(value);
            // SDK 先拦截超大值；服务端也会独立验证，不能只依赖客户端。
            if (bytes == null || bytes.length > Wire.MAX_PAYLOAD)
                throw new GlobalDataException(Wire.QUOTA_EXCEEDED, "value exceeds 64 KiB");
            // schema 与 payload 同时落在服务端，读取时 Codec 可据版本兼容旧值。
            Bundle encoded = new Bundle(); encoded.putString(Wire.SCHEMA_ID, key.codec.schemaId());
            encoded.putInt(Wire.SCHEMA_VERSION, key.codec.schemaVersion());
            encoded.putString(Wire.ENCODING, key.codec.encoding());
            encoded.putByteArray(Wire.PAYLOAD, bytes);
            TLog.d(TAG, "write encoded schema=" + encoded.getString(Wire.SCHEMA_ID)
                    + " version=" + encoded.getInt(Wire.SCHEMA_VERSION) + " bytes=" + bytes.length);
            Bundle request = key.wire();
            // CAS 除 revision 外还比较服务实例，防止 system_server 重启后的 ABA。
            if (mode == Wire.IF_REVISION) request.putString(Wire.EXPECTED_EPOCH, expectedEpoch);
            // 持久化后端确认提交才返回 OK；服务端负责发数据通知。
            Bundle result = transport().write(request, encoded, mode, revision); check(result);
            WriteResult written = new WriteResult(result.getLong(Wire.REVISION), result.getString(Wire.EPOCH));
            TLog.d(TAG, "write result " + TLog.address(key) + " revision=" + written.revision
                    + " epoch=" + written.serviceEpoch + " ms=" + ((System.nanoTime() - started) / 1_000_000L));
            return written;
        } catch (RemoteException e) { onDeath(); throw failed(e); }
        catch (GlobalDataException e) {
            TLog.d(TAG, "write rejected " + TLog.address(key) + " status=" + e.status);
            throw e;
        }
        catch (Exception e) {
            TLog.e(TAG, "write encode failure type=" + e.getClass().getSimpleName());
            throw new GlobalDataException(Wire.BAD_REQUEST, "encode failed", e);
        }
    }
    /**
     * 便利的“读取→计算→CAS”修改，遇版本冲突最多重试三次。
     * @param key 要修改的地址
     * @param updater 旧值到新值的函数；Key 不存在时旧值为 null，且可能执行多次，应避免副作用
     * @return 成功提交的新版本；多次冲突后返回 CONFLICT
     */
    public <T> CompletableFuture<WriteResult> update(DataKey<T> key, UnaryOperator<T> updater) {
        return CompletableFuture.supplyAsync(() -> {
            for (int i = 0; i < 3; i++) {
                TLog.d(TAG, "CAS attempt=" + (i + 1) + " " + TLog.address(key));
                DataSnapshot<T> old = readBlocking(key);
                T next = updater.apply(old.value);
                // 只对冲突重新读取；权限、编码或服务错误应直接交给业务处理。
                try { return writeBlocking(key, next, Wire.IF_REVISION,
                        old.revision, old.serviceEpoch); }
                catch (GlobalDataException e) {
                    if (e.status != Wire.CONFLICT) throw e;
                    TLog.d(TAG, "CAS conflict attempt=" + (i + 1) + " " + TLog.address(key));
                }
            }
            TLog.d(TAG, "CAS retry limit " + TLog.address(key));
            throw new GlobalDataException(Wire.CONFLICT, "CAS retry limit reached");
        }, io);
    }
    /**
     * 无条件删除；不存在视为正常完成，成功删除时推进同一 owner 地址的高水位。
     * @param key 要删除的地址
     * @return 删除后的版本，或不存在时的当前版本高水位
     */
    public CompletableFuture<WriteResult> remove(DataKey<?> key) {
        return CompletableFuture.supplyAsync(() -> removeBlocking(key, -1, null), io);
    }
    /**
     * 仅在快照的 epoch/revision 仍匹配时删除。
     * @param key 与 expected 对应的数据地址
     * @param expected 先前读取的快照
     * @return 删除后的版本；不存在时高层同样按正常结果处理
     */
    public CompletableFuture<WriteResult> removeIfRevision(DataKey<?> key, DataSnapshot<?> expected) {
        if (expected == null || expected.serviceEpoch == null)
            throw new IllegalArgumentException("CAS delete requires a snapshot with service epoch");
        return CompletableFuture.supplyAsync(() -> removeBlocking(key,
                expected.revision, expected.serviceEpoch), io);
    }
    /** 删除请求共用的后台实现；-1 表示不检查 revision。 */
    private WriteResult removeBlocking(DataKey<?> key, long expectedRevision,
            String expectedEpoch) {
        background();
        long started = System.nanoTime();
        TLog.d(TAG, "delete request " + TLog.address(key) + " expectedRevision="
                + expectedRevision + " expectedEpoch=" + expectedEpoch);
        try {
            Bundle request = key.wire();
            if (expectedRevision >= 0) request.putString(Wire.EXPECTED_EPOCH, expectedEpoch);
            Bundle result = transport().delete(request, expectedRevision);
            if (result == null) throw new GlobalDataException(Wire.STORAGE_UNAVAILABLE, "null response");
            // 重复删除不存在的 Key 不当作业务错误，但保留服务端版本高水位。
            if (result.getInt(Wire.STATUS, Wire.BAD_REQUEST) != Wire.NOT_FOUND) check(result);
            WriteResult removed = new WriteResult(result.getLong(Wire.REVISION), result.getString(Wire.EPOCH));
            TLog.d(TAG, "delete result " + TLog.address(key) + " status="
                    + result.getInt(Wire.STATUS) + " revision=" + removed.revision
                    + " epoch=" + removed.serviceEpoch + " ms=" + ((System.nanoTime() - started) / 1_000_000L));
            return removed;
        } catch (RemoteException e) { onDeath(); throw failed(e); }
    }
    /** 通过独立的数据和事件入口发送请求，服务端用真实 UID 核对 owner。 */
    private void aclBlocking(Bundle address, String targetPackage, int rights, boolean data,
                             boolean grant) {
        background();
        try {
            IGlobalDataTransport service = transport();
            if (data) {
                check(grant ? service.grantData(address, targetPackage, rights)
                        : service.revokeData(address, targetPackage, rights));
            } else {
                check(grant ? service.grantEvent(address, targetPackage, rights)
                        : service.revokeEvent(address, targetPackage, rights));
            }
        } catch (RemoteException e) { onDeath(); throw failed(e); }
    }

    private CompletableFuture<Void> acl(Bundle address, String targetPackage, int rights,
                                        boolean data, boolean grant) {
        return CompletableFuture.runAsync(
                () -> aclBlocking(address, targetPackage, rights, data, grant), io);
    }

    /**
     * 为已安装目标包授予指定 Key 的权限。DEVICE_DE 授权在该包以相同签名安装的各用户下生效。
     * @param key 要授权的完整 DataKey
     * @param targetPackage 被授权包名，服务端绑定其当前签名
     * @param rights Wire.READ/WRITE/DELETE/OBSERVE 的按位或结果
     * @return 授权持久化成功时正常完成的 Future
     */
    public CompletableFuture<Void> grantData(DataKey<?> key, String targetPackage, int rights) {
        return acl(key.wire(), targetPackage, rights, true, true);
    }
    /**
     * 将同一条数据授予多个 App。
     * 此方法可从主线程调用，在 manager 的 I/O 队列按集合迭代顺序逐个授权；重复包名只调用一次。
     * 这不是原子事务：某个包授权失败时停止处理后续包，先前成功的授权仍然有效。
     * Future 由后台线程完成；界面更新需切回主线程，manager 用毕仍需关闭。
     * @param key 要授权的完整 DataKey
     * @param targetPackages 非空目标包集合；目标 App 均须已安装，调用期间修改原集合不影响已排队任务
     * @param rights 每个目标包相同的数据权限位，使用 Wire.READ/WRITE/DELETE/OBSERVE 按位或
     * @return 全部目标包授权成功后正常完成的 Future；服务端拒绝时异常包含出错包名和状态码
     * @throws IllegalArgumentException 集合为空或包含空包名
     */
    public CompletableFuture<Void> grantDataToApps(DataKey<?> key, Collection<String> targetPackages,
                                                   int rights) {
        if (targetPackages == null || targetPackages.isEmpty())
            throw new IllegalArgumentException("targetPackages must not be empty");
        // 保留调用方顺序并去重，避免同一包重复写入持久化 ACL。
        List<String> packages = new ArrayList<>(new LinkedHashSet<>(targetPackages));
        for (String targetPackage : packages) {
            if (targetPackage == null || targetPackage.isBlank())
                throw new IllegalArgumentException("targetPackages contains an empty package name");
        }
        Bundle address = key.wire();
        // 整批操作占用同一个串行任务，调用方可以等待这个 Future 后再写入共享数据。
        return CompletableFuture.runAsync(() -> {
            for (String targetPackage : packages) {
                try { aclBlocking(address, targetPackage, rights, true, true); }
                catch (GlobalDataException e) {
                    throw new GlobalDataException(e.status,
                            "grantData failed for " + targetPackage + ": " + e.getMessage(), e);
                }
            }
        }, io);
    }
    /**
     * 从目标包移除指定 Key 上的定向权限位，未移除的权限继续有效。
     * @param key 要撤权的完整 DataKey
     * @param targetPackage 被撤销授权的包
     * @param rights 需要移除的 Wire 数据权限位
     * @return 撤销持久化成功时正常完成的 Future
     */
    public CompletableFuture<Void> revokeData(DataKey<?> key, String targetPackage, int rights) {
        return acl(key.wire(), targetPackage, rights, true, false);
    }
    private CompletableFuture<Void> changeDataAudience(
            DataKey<?> key, int audience, int rights, boolean grant) {
        return CompletableFuture.runAsync(() -> {
            Bundle address = key.wire();
            try {
                IGlobalDataTransport service = transport();
                check(grant ? service.grantDataAudience(address, audience, rights)
                        : service.revokeDataAudience(address, audience, rights));
            } catch (RemoteException e) {
                onDeath();
                throw failed(e);
            }
        }, io);
    }

    /** 将一个 DEVICE_DE Key 授权给所有 Android 用户下的已安装 App。Future 在规则持久化后完成。 */
    public CompletableFuture<Void> grantDeviceDataAll(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_DEVICE_ALL, rights, true);
    }

    /** 仅移除此 Key 在 {@link #grantDeviceDataAll} 中声明的指定权限位。 */
    public CompletableFuture<Void> revokeDeviceDataAll(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_DEVICE_ALL, rights, false);
    }

    /** 将一个 USER_DE 或 USER_CE Key 授权给本用户所有已安装 App。Future 在规则持久化后完成。 */
    public CompletableFuture<Void> grantUserDataAll(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_USER_ALL, rights, true);
    }

    /** 仅移除此 Key 在 {@link #grantUserDataAll} 中声明的指定权限位。 */
    public CompletableFuture<Void> revokeUserDataAll(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_USER_ALL, rights, false);
    }

    /** 将一个 USER_DE 或 USER_CE Key 授权给本用户的 ROM 预装 App。Future 在规则持久化后完成。 */
    public CompletableFuture<Void> grantUserDataPreinstalledApps(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_USER_PREINSTALLED, rights, true);
    }

    /** 仅移除此 Key 在 {@link #grantUserDataPreinstalledApps} 中声明的指定权限位。 */
    public CompletableFuture<Void> revokeUserDataPreinstalledApps(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_USER_PREINSTALLED, rights, false);
    }

    /** 将一个 USER_DE 或 USER_CE Key 授权给本用户与 owner 当前签名一致的 App。Future 在规则持久化后完成。 */
    public CompletableFuture<Void> grantUserDataSameSignatureApps(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_USER_SAME_SIGNATURE, rights, true);
    }

    /** 仅移除此 Key 在 {@link #grantUserDataSameSignatureApps} 中声明的指定权限位。 */
    public CompletableFuture<Void> revokeUserDataSameSignatureApps(DataKey<?> key, int rights) {
        return changeDataAudience(key, Wire.AUDIENCE_USER_SAME_SIGNATURE, rights, false);
    }

    /**
     * 针对完整 topic 授予发布和/或订阅权限，独立于数据 Key 的授权。
     * @param topic 事件地址
     * @param targetPackage 被授权包名
     * @param rights Wire.PUBLISH/SUBSCRIBE 的按位或结果
     * @return 授权结果 Future
     */
    public CompletableFuture<Void> grantEvent(EventTopic topic, String targetPackage, int rights) {
        return acl(topic.wire(), targetPackage, rights, false, true);
    }
    /**
     * 撤销目标包在完整 topic 上的指定位。
     * @param topic 事件地址
     * @param targetPackage 被撤销授权的包
     * @param rights 需要移除的事件权限位
     * @return 撤销结果 Future
     */
    public CompletableFuture<Void> revokeEvent(EventTopic topic, String targetPackage, int rights) {
        return acl(topic.wire(), targetPackage, rights, false, false);
    }
    /**
     * 监听单个 Key，收到变更通知后才读取当前快照。注册、重复调用及重同步均不主动读取。
     * 同一 manager 内，完整地址和 listener 实例相同的调用共享订阅及首次调用的 Codec 和 Executor。
     * @param key 要观察的类型化地址
     * @param callbackExecutor 执行 DataListener 回调的 Executor
     * @param listener 变更快照、重同步和错误的接收方
     * @return 服务端注册成功后得到的可关闭订阅
     */
    public <T> CompletableFuture<Subscription> observe(DataKey<T> key,
            Executor callbackExecutor, DataListener<T> listener) {
        return observeInternal(key, callbackExecutor, listener, false);
    }

    /**
     * 先注册单个 Key 的观察者，再主动读取当前值；后续通知也触发重新读取。
     * 同一 manager 内，完整地址和 listener 实例均相同的调用复用订阅及首次调用的 Codec 和 Executor。
     * 每次返回独立的 Future，取消它只取消本次等待。成功时返回同一个句柄，关闭句柄即结束共享订阅。
     * 首次注册期间共享初始读取。注册成功后，每次重复调用都会重读当前值，读取结果通过原 listener 交付。
     * 与 observe 共享订阅时，本次调用会请求读回，并为该订阅启用重同步时自动读回。
     * @param key 要观察的类型化地址
     * @param callbackExecutor 执行 DataListener 回调的 Executor，可传主线程 Executor
     * @param listener 初始值、后续变化、重同步和错误的接收方
     * @return 成功注册后的可关闭订阅；重复调用的 Future 不等待重读完成
     */
    public <T> CompletableFuture<Subscription> observeAndRead(DataKey<T> key,
            Executor callbackExecutor, DataListener<T> listener) {
        return observeInternal(key, callbackExecutor, listener, true);
    }

    private <T> CompletableFuture<Subscription> observeInternal(DataKey<T> key,
            Executor callbackExecutor, DataListener<T> listener, boolean readNow) {
        TLog.d(TAG, "observe request readNow=" + readNow + " " + TLog.address(key));
        DataObserveIdentity identity = new DataObserveIdentity(key.store, key.scope,
                key.ownerPackage, key.key, listener);
        DataSub<?> sub;
        synchronized (subscriptionLock) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("closed"));
            sub = dataSubscriptions.get(identity);
            if (sub == null) {
                DataSub<T> created = new DataSub<>(identity, key, callbackExecutor, listener, readNow);
                dataSubscriptions.put(identity, created);
                subscriptions.add(created);
                io.execute(() -> startObservation(created));
                sub = created;
            } else {
                TLog.d(TAG, "observe reused " + TLog.address(key));
                if (readNow) {
                    boolean firstReadRequest = !sub.readOnResync;
                    sub.readOnResync = true;
                    // 若首次注册已经决定跳过读取，新到的首个读取请求须单独入队。
                    // 否则在注册期间共用初始读取，注册成功后的调用每次都读回。
                    boolean registered = sub.ready.isDone() && !sub.ready.isCompletedExceptionally();
                    if (registered || (firstReadRequest && sub.initialReadDecided)) sub.queueRefresh();
                }
            }
        }
        // 只返回派生 Future，调用方的 cancel/complete 不会影响共享的注册结果。
        return sub.ready.thenApply(subscription -> subscription);
    }

    private void startObservation(DataSub<?> sub) {
        try {
            if (sub.stopped) throw new IllegalStateException("closed");
            sub.register(dataObservationSource.connect());
            boolean readInitially;
            synchronized (subscriptionLock) {
                readInitially = sub.readOnResync;
                sub.initialReadDecided = true;
            }
            if (readInitially) sub.refresh();
            if (sub.stopped) throw new IllegalStateException("closed");
            sub.ready.complete(sub);
        } catch (Throwable failure) {
            TLog.w(TAG, "observe failed type=" + failure.getClass().getSimpleName());
            sub.close();
            sub.ready.completeExceptionally(failure);
        }
    }

    /** 数据地址按字段比较，业务 listener 则按实例判断，即使它覆写了 equals。 */
    private record DataObserveIdentity(int store, int scope, String owner, String key, DataListener<?> listener) {
        @Override public boolean equals(Object other) {
            if (!(other instanceof DataObserveIdentity that)) return false;
            return store == that.store && scope == that.scope && owner.equals(that.owner)
                    && key.equals(that.key) && listener == that.listener;
        }

        @Override public int hashCode() {
            return Objects.hash(store, scope, owner, key, System.identityHashCode(listener));
        }
    }
    /** @return 复用当前 manager 的无载荷事件门面，不新建 Binder 服务 */
    public GlobalEventBus events() { return new GlobalEventBus(this); }
    /**
     * 固定 Memory Store 地址前缀，简化多次读写同一 scope 和 owner 的代码。
     * @param scope 用户/设备作用域
     * @param ownerPackage owner 包名
     * @return Memory 便利门面
     */
    public GlobalStore memory(int scope, String ownerPackage) {
        return new GlobalStore(this, Wire.MEMORY, scope, ownerPackage);
    }
    /**
     * 固定 File Store 地址前缀，服务端按 scope 把值保存到 DE/CE 目录。
     * @param scope 用户/设备作用域
     * @param ownerPackage owner 包名
     * @return File 便利门面
     */
    public GlobalStore file(int scope, String ownerPackage) {
        return new GlobalStore(this, Wire.FILE, scope, ownerPackage);
    }
    /**
     * 固定 Database Store 地址前缀，服务端在对应用户/作用域的 SQLite 中读写。
     * @param scope 用户/设备作用域
     * @param ownerPackage owner 包名
     * @return Database 便利门面
     */
    public GlobalStore database(int scope, String ownerPackage) {
        return new GlobalStore(this, Wire.DATABASE, scope, ownerPackage);
    }
    /** EventBus.post 的实际后台 Binder 调用；成功表示接受排队，事件不落盘。 */
    CompletableFuture<Void> post(EventTopic topic) {
        return CompletableFuture.runAsync(() -> {
            long started = System.nanoTime();
            TLog.d(TAG, "event publish request " + TLog.address(topic));
            try {
                check(transport().publishEvent(topic.wire()));
                TLog.d(TAG, "event publish accepted " + TLog.address(topic)
                        + " ms=" + ((System.nanoTime() - started) / 1_000_000L));
            }
            catch (RemoteException e) { onDeath(); throw failed(e); }
        }, io);
    }
    /** 注册 EventBus 的在线 topic 监听；与数据订阅共用重连和关闭逻辑。 */
    CompletableFuture<Subscription> subscribe(EventTopic topic, Executor callbackExecutor,
                                               java.util.function.Consumer<EventTopic> listener) {
        TLog.d(TAG, "event subscribe request " + TLog.address(topic));
        synchronized (subscriptionLock) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("closed"));
            return CompletableFuture.supplyAsync(() -> {
                EventSub sub = new EventSub(topic, callbackExecutor, listener);
                synchronized (subscriptionLock) {
                    if (closed) throw new IllegalStateException("closed");
                    subscriptions.add(sub);
                }
                try {
                    sub.register(transport());
                    if (sub.stopped) throw new IllegalStateException("closed");
                    return sub;
                } catch (RuntimeException e) {
                    TLog.w(TAG, "event subscribe failed type=" + e.getClass().getSimpleName());
                    sub.close();
                    throw e;
                }
            }, io);
        }
    }

    /** 保存注册时的服务实例及其退订动作，重连后旧 ID 仍只交给原 Binder。 */
    private record Registration(Object connection, Runnable unsubscribe) {}

    /** 数据与事件订阅共用的关闭状态，远端注册和退订只在 I/O 队列内执行。 */
    private abstract class BaseSub implements Subscription {
        private static final String TAG = "GlobalDataManager.BaseSub";

        /** 当前服务实例分配的订阅 ID；服务重启后会被替换。 */
        volatile long id;
        /** 停止标志使已排队但尚未投递的回调不再触达业务代码。 */
        volatile boolean stopped;
        Registration registration;

        boolean isRegisteredOn(Object connection) {
            return registration != null && registration.connection() == connection;
        }

        void setRegistration(Object connection, long id, Runnable unsubscribe) {
            Registration previous = registration;
            this.id = id;
            registration = new Registration(connection, unsubscribe);
            if (previous != null) previous.unsubscribe().run();
        }

        private void releaseRegistration() {
            Registration previous = registration;
            registration = null;
            if (previous != null) previous.unsubscribe().run();
        }
        /** 仅数据订阅需通知 UI 重同步；事件订阅保持空实现。 */
        void resync() {}
        /** 从 manager 生命周期移除订阅，并在 I/O 线程向原服务实例退订。 */
        @Override public void close() { stop(); }

        boolean stop() {
            synchronized (subscriptionLock) {
                if (stopped) return false;
                TLog.d(TAG, "subscription close id=" + id + " type=" + getClass().getSimpleName());
                stopped = true;
                subscriptions.remove(this);
                if (this instanceof DataSub<?> data) dataSubscriptions.remove(data.identity, data);
                // 出队时注册可能已经返回，届时再取其真实 ID 并退订。
                io.execute(this::releaseRegistration);
                return true;
            }
        }
        /** 数据订阅可把权限失效通知业务；事件订阅没有错误回调。 */
        void notifyFailure(Throwable error) {}
    }
    /** 一组数据地址和 listener 对应一个远端观察者，收到通知后读取当前快照。 */
    private final class DataSub<T> extends BaseSub {
        private static final String TAG = "GlobalDataManager.DataSub";

        final DataObserveIdentity identity;
        final CompletableFuture<Subscription> ready = new CompletableFuture<>();
        final DataKey<T> key;
        final Executor callback;
        final DataListener<T> listener;
        /** observeAndRead 会为该共享订阅启用自动补读，Binder 通知线程也会检查此标记。 */
        volatile boolean readOnResync;
        /** 受 subscriptionLock 保护，用于判断首次注册任务还能否接纳读回请求。 */
        boolean initialReadDecided;

        /** 每个订阅单独包装 SerialExecutor，保持它自己的回调顺序。 */
        DataSub(DataObserveIdentity identity, DataKey<T> key, Executor callback, DataListener<T> listener,
                boolean readNow) {
            this.identity = identity;
            this.key = key;
            this.callback = new SerialExecutor(callback);
            this.listener = listener;
            this.readOnResync = readNow;
        }

        /** 注册单个 Key；远端只返回 ID，初始快照由 refresh 单独读取。 */
        void register(DataObservationConnection connection) {
            Object session = connection.identity();
            if (stopped || isRegisteredOn(session)) return;
            long id = connection.subscribe(key, this::onDataChanged, this::onResyncRequired);
            // AIDL 只返回 -1 而非详细状态，当前客户端统一映射为权限拒绝。
            if (id <= 0) throw new GlobalDataException(Wire.PERMISSION_DENIED, "data subscription rejected");
            setRegistration(session, id, () -> {
                TLog.d(TAG, "data unsubscribe id=" + id + " " + TLog.address(key));
                connection.unsubscribe(id);
            });
            TLog.d(TAG, "data subscribed id=" + id + " " + TLog.address(key));
        }

        private void onDataChanged() {
            TLog.d(TAG, "data invalidation id=" + id + " " + TLog.address(key));
            queueRefresh();
        }

        private void onResyncRequired(String epoch) {
            if (stopped) return;
            TLog.w(TAG, "data resync required id=" + id);
            TLog.d(TAG, "data resync epoch=" + epoch + " " + TLog.address(key));
            boolean readAfterSignal = readOnResync;
            resync();
            if (readAfterSignal) queueRefresh();
        }

        private void queueRefresh() {
            synchronized (subscriptionLock) {
                if (!stopped && !closed) io.execute(this::refresh);
            }
        }
        /** 在后台读当前快照，再按调用方指定的 Executor 交付业务回调。 */
        void refresh() {
            if (stopped) return;
            TLog.d(TAG, "data refresh id=" + id + " " + TLog.address(key));
            try {
                DataSnapshot<T> snapshot = dataObservationSource.read(key);
                TLog.d(TAG, "data callback queued id=" + id + " present=" + snapshot.present
                        + " revision=" + snapshot.revision);
                callback.execute(() -> { if (!stopped) listener.onChanged(snapshot); });
            } catch (Throwable e) {
                TLog.w(TAG, "data refresh failed id=" + id + " type=" + e.getClass().getSimpleName());
                // 读取失败不会把旧值当作新值通知业务。
                callback.execute(() -> { if (!stopped) listener.onError(e); });
            }
        }
        /** 服务重启或通知溢出时提醒界面当前显示可能暂时过期。 */
        @Override void resync() {
            TLog.d(TAG, "data resync callback id=" + id + " " + TLog.address(key));
            if (!stopped) callback.execute(() -> {
                if (!stopped) listener.onResyncRequired();
            });
        }
        /** 重连后若权限被撤销，将失败交给数据监听者。 */
        @Override void notifyFailure(Throwable error) {
            TLog.w(TAG, "data subscription failed id=" + id
                    + " type=" + error.getClass().getSimpleName());
            callback.execute(() -> { if (!closed) listener.onError(error); });
        }
    }
    /** 在线 topic 订阅，不保存事件、也不在重连后重放离线事件。 */
    private final class EventSub extends BaseSub {
        private static final String TAG = "GlobalDataManager.EventSub";

        /** 完整 topic 地址与按订阅排序的回调执行器。 */
        final EventTopic topic; final Executor callback;
        /** 业务只接收 EventTopic，不接收来自服务端的任意业务对象。 */
        final java.util.function.Consumer<EventTopic> listener;
        /** oneway Binder 回调把本地已约定的 topic 投递给 App。 */
        final IEventListener observer = new IEventListener.Stub() {
            /** 服务端事件 Bundle 仅作到达信号，不包含业务 payload。 */
            @Override public void onEvent(Bundle event) {
                TLog.d(TAG, "event arrived id=" + id + " " + TLog.address(topic));
                if (!stopped) callback.execute(() -> {
                    if (!stopped) listener.accept(topic);
                });
            }
        };
        /** 为本订阅创建独立的串行回调队列。 */
        EventSub(EventTopic topic, Executor callback, java.util.function.Consumer<EventTopic> listener) {
            this.topic = topic; this.callback = new SerialExecutor(callback); this.listener = listener;
        }
        /** 在新服务实例重新注册 topic；旧服务期间的事件不会补发。 */
        void register(IGlobalDataTransport t) {
            Object session = t.asBinder();
            if (stopped || isRegisteredOn(session)) return;
            long id;
            try { id = t.subscribeEvent(topic.wire(), observer); }
            catch (RemoteException e) { throw failed(e); }
            // AIDL 失败只返回 -1，无法仅从这里区分权限和数量限制。
            if (id <= 0) throw new GlobalDataException(Wire.PERMISSION_DENIED, "event subscription rejected");
            setRegistration(session, id, () -> {
                TLog.d(TAG, "event unsubscribe id=" + id + " " + TLog.address(topic));
                try { t.unsubscribeEvent(id); } catch (RemoteException ignored) {}
            });
            TLog.d(TAG, "event subscribed id=" + id + " " + TLog.address(topic));
        }
    }
    /** 停止重连和新任务，关闭所有订阅并解除 Binder 死亡监听。 */
    @Override public void close() {
        synchronized (subscriptionLock) {
            if (closed) return;
            TLog.d(TAG, "manager close subscriptions=" + subscriptions.size());
            closed = true;
            // 标记所有在途订阅为停止，退订排在注册任务后，Binder 返还 ID 后即可清理。
            for (BaseSub sub : subscriptions) sub.close();
            if (retryTask != null) { retryTask.cancel(false); retryTask = null; }
            reconnect.shutdownNow();
            io.execute(this::disconnect);
            io.shutdown();
        }
    }

    private synchronized void disconnect() {
        IGlobalDataTransport t = remote;
        remote = null;
        if (t != null) t.asBinder().unlinkToDeath(death, 0);
    }
}
