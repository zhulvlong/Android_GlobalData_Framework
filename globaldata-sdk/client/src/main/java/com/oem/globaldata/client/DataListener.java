package com.oem.globaldata.client;

/** 单个 DataKey 的状态监听；回调由调用方提供的 Executor 串行执行。 */
public interface DataListener<T> {
    /**
     * 收到变更通知后回调当前值快照，或 observeAndRead 主动读回的快照。
     * @param snapshot 当前快照；连续写入可能合并成同一个最终状态
     */
    void onChanged(DataSnapshot<T> snapshot);
    /** 服务死亡或通知队列溢出时提示可能错过变更；仅 observeAndRead 模式会自动补读。 */
    default void onResyncRequired() {}
    /**
     * 初始/后续读取或恢复订阅失败；默认忽略，建议业务界面覆盖。
     * @param error 失败原因，可用于界面提示或日志
     */
    default void onError(Throwable error) {}
}
