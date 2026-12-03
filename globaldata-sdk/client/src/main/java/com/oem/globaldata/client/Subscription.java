package com.oem.globaldata.client;

/** 一个数据 Key 或事件 Topic 的订阅句柄，归创建它的 GlobalDataManager 管理。 */
public interface Subscription extends AutoCloseable {
    /** 取消本订阅。重复注册若返回同一共享句柄，任意一次关闭都会结束它；manager.close 也会清理。 */
    @Override void close();
}
