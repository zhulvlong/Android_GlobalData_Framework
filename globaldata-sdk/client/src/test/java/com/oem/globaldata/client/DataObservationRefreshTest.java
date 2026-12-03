package com.oem.globaldata.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.oem.globaldata.ipc.Wire;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.Test;

public final class DataObservationRefreshTest {
    private static final DataKey<Boolean> KEY =
            DataKey.of(Wire.MEMORY, Wire.USER_CE, "test.owner", "enabled", Codecs.BOOLEAN);
    private static final DataKey<Boolean> OTHER_KEY =
            DataKey.of(Wire.MEMORY, Wire.USER_CE, "test.owner", "other", Codecs.BOOLEAN);

    @Test public void observeRegistersOnceAndWaitsForAChange() throws Exception {
        FakeSource source = new FakeSource();
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            Subscription first = get(manager.observe(KEY, Runnable::run, listener));
            assertSame(first, get(manager.observe(KEY, Runnable::run, listener)));
            drainIo(manager);
            assertEquals(1, source.registrations.get());
            assertEquals(0, source.reads.get());
            assertTrue(listener.snapshots.isEmpty());

            source.changed.run();
            assertEquals(1L, next(listener.snapshots).revision);
            assertEquals(1, source.reads.get());
        }
    }

    @Test public void observeSignalsOverflowAndReconnectWithoutReading() throws Exception {
        FakeSource source = new FakeSource();
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            Subscription handle = get(manager.observe(KEY, Runnable::run, listener));
            source.resync.accept("test");
            next(listener.resyncs);
            drainIo(manager);
            assertEquals(0, source.reads.get());

            source.session = new Object();
            manager.onDeath();
            next(listener.resyncs);
            await(source.registeredAgain);
            drainIo(manager);
            assertSame(handle, get(manager.observe(KEY, Runnable::run, listener)));
            assertEquals(2, source.registrations.get());
            assertEquals(0, source.reads.get());
            assertTrue(listener.snapshots.isEmpty());

            source.changed.run();
            next(listener.snapshots);
            assertEquals(1, source.reads.get());
        }
    }

    @Test public void storeObserveAndObserveAndReadShareAndUpgradeTheSubscription() throws Exception {
        FakeSource source = new FakeSource();
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            GlobalStore store = manager.memory(KEY.scope, KEY.ownerPackage);
            Subscription handle = get(store.observe(KEY.key, KEY.codec, Runnable::run, listener));
            assertEquals(0, source.reads.get());

            assertSame(handle, get(store.observeAndRead(KEY.key, KEY.codec, Runnable::run, listener)));
            next(listener.snapshots);
            assertSame(handle, get(store.observe(KEY.key, KEY.codec, Runnable::run, listener)));
            drainIo(manager);
            assertEquals(1, source.registrations.get());
            assertEquals(1, source.reads.get());

            source.resync.accept("test");
            next(listener.resyncs);
            next(listener.snapshots);
            assertEquals(2, source.reads.get());

            source.session = new Object();
            manager.onDeath();
            next(listener.resyncs);
            next(listener.snapshots);
            assertEquals(2, source.registrations.get());
            assertEquals(3, source.reads.get());
        }
    }

    @Test public void observeAndReadDuringPendingObserveRequestsExactlyOneInitialRead() throws Exception {
        FakeSource source = new FakeSource();
        Gate registration = new Gate();
        source.firstRegistrationGate = registration;
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            CompletableFuture<Subscription> first = manager.observe(KEY, Runnable::run, listener);
            await(registration.entered);
            CompletableFuture<Subscription> second = manager.observeAndRead(KEY, Runnable::run, listener);
            CompletableFuture<Subscription> third = manager.observeAndRead(KEY, Runnable::run, listener);
            registration.release.countDown();

            assertSame(get(first), get(second));
            assertSame(get(first), get(third));
            drainIo(manager);
            assertEquals(1, source.registrations.get());
            assertEquals(1, source.reads.get());
            assertEquals(1, listener.snapshots.size());
        } finally {
            registration.release.countDown();
        }
    }

    @Test public void repeatedCallReadsAgainAndDeliversUnchangedRevision() throws Exception {
        FakeSource source = new FakeSource();
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            Subscription first = get(manager.observeAndRead(KEY, Runnable::run, listener));
            DataSnapshot<Boolean> initial = next(listener.snapshots);

            DataKey<Boolean> sameAddress = DataKey.of(KEY.store, KEY.scope, KEY.ownerPackage, KEY.key, KEY.codec);
            Subscription second = get(manager.observeAndRead(sameAddress, Runnable::run, listener));
            DataSnapshot<Boolean> refreshed = next(listener.snapshots);

            assertSame(first, second);
            assertEquals(initial.revision, refreshed.revision);
            assertEquals(1, source.registrations.get());
            assertEquals(2, source.reads.get());
        }
    }

    @Test public void callsDuringInitialReadShareTheInitialSnapshot() throws Exception {
        FakeSource source = new FakeSource();
        Gate initialRead = new Gate();
        source.readGate = initialRead;
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            CompletableFuture<Subscription> first = manager.observeAndRead(KEY, Runnable::run, listener);
            await(initialRead.entered);
            CompletableFuture<Subscription> second = manager.observeAndRead(KEY, Runnable::run, listener);
            initialRead.release.countDown();

            assertSame(get(first), get(second));
            // 另一个地址的注册排在前面提交的任务之后，用它确认队列已处理完毕。
            get(manager.observeAndRead(OTHER_KEY, Runnable::run, snapshot -> {}));
            assertEquals(1, source.registrations.get());
            assertEquals(1, source.reads.get());
            assertEquals(1, listener.snapshots.size());
        } finally {
            initialRead.release.countDown();
        }
    }

    @Test public void repeatingInsideTheFirstInlineCallbackSharesThePendingSubscription() throws Exception {
        FakeSource source = new FakeSource();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            CompletableFuture<Subscription> repeated = new CompletableFuture<>();
            AtomicInteger callbacks = new AtomicInteger();
            DataListener<Boolean> listener = new DataListener<>() {
                @Override public void onChanged(DataSnapshot<Boolean> snapshot) {
                    if (callbacks.incrementAndGet() != 1) return;
                    manager.observeAndRead(KEY, Runnable::run, this).whenComplete((subscription, error) -> {
                        if (error == null) repeated.complete(subscription);
                        else repeated.completeExceptionally(error);
                    });
                }
            };

            assertSame(get(manager.observeAndRead(KEY, Runnable::run, listener)), get(repeated));
            get(manager.observeAndRead(OTHER_KEY, Runnable::run, snapshot -> {}));
            assertEquals(1, source.registrations.get());
            assertEquals(1, source.reads.get());
            assertEquals(1, callbacks.get());
        }
    }

    @Test public void refreshFailureGoesToListenerAndLaterReadCanSucceed() throws Exception {
        FakeSource source = new FakeSource();
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            Subscription handle = get(manager.observeAndRead(KEY, Runnable::run, listener));
            next(listener.snapshots);
            IllegalStateException failure = new IllegalStateException("read unavailable");
            source.failure = failure;

            assertSame(handle, get(manager.observeAndRead(KEY, Runnable::run, listener)));
            assertSame(failure, next(listener.errors));

            source.failure = null;
            assertSame(handle, get(manager.observeAndRead(KEY, Runnable::run, listener)));
            next(listener.snapshots);
            assertEquals(1, source.registrations.get());
            assertEquals(3, source.reads.get());
        }
    }

    @Test public void closingBeforeQueuedRefreshPreventsReadAndCallback() throws Exception {
        FakeSource source = new FakeSource();
        Gate otherRegistration = new Gate();
        source.otherRegistrationGate = otherRegistration;
        RecordingListener listener = new RecordingListener();
        try (GlobalDataManager manager = new GlobalDataManager(null, source)) {
            Subscription handle = get(manager.observeAndRead(KEY, Runnable::run, listener));
            next(listener.snapshots);
            CompletableFuture<Subscription> other = manager.observeAndRead(OTHER_KEY, Runnable::run, snapshot -> {});
            await(otherRegistration.entered);

            assertSame(handle, get(manager.observeAndRead(KEY, Runnable::run, listener)));
            handle.close();
            otherRegistration.release.countDown();
            get(other);
            await(source.unsubscribed);
            assertEquals(1, source.reads.get());
            assertTrue(listener.snapshots.isEmpty());
            assertTrue(listener.errors.isEmpty());
        } finally {
            otherRegistration.release.countDown();
        }
    }

    private static <T> T get(CompletableFuture<T> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }

    private static void drainIo(GlobalDataManager manager) throws Exception {
        // 新 listener 的注册和此前任务使用同一条 I/O 队列。
        get(manager.observe(OTHER_KEY, Runnable::run, new RecordingListener())).close();
    }

    private static <T> T next(BlockingQueue<T> queue) throws InterruptedException {
        T value = queue.poll(5, TimeUnit.SECONDS);
        assertTrue("timed out waiting for listener", value != null);
        return value;
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue("timed out waiting for I/O", latch.await(5, TimeUnit.SECONDS));
    }

    private static final class RecordingListener implements DataListener<Boolean> {
        final BlockingQueue<DataSnapshot<Boolean>> snapshots = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        final BlockingQueue<Boolean> resyncs = new LinkedBlockingQueue<>();

        @Override public void onChanged(DataSnapshot<Boolean> snapshot) { snapshots.add(snapshot); }
        @Override public void onResyncRequired() { resyncs.add(true); }
        @Override public void onError(Throwable failure) { errors.add(failure); }
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void pause() {
            entered.countDown();
            try { await(release); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class FakeSource implements GlobalDataManager.DataObservationSource,
            GlobalDataManager.DataObservationConnection {
        final AtomicInteger registrations = new AtomicInteger();
        final AtomicInteger reads = new AtomicInteger();
        final CountDownLatch unsubscribed = new CountDownLatch(1);
        final CountDownLatch registeredAgain = new CountDownLatch(1);
        volatile Object session = new Object();
        volatile Runnable changed;
        volatile Consumer<String> resync;
        volatile Gate firstRegistrationGate;
        volatile Gate readGate;
        volatile Gate otherRegistrationGate;
        volatile RuntimeException failure;

        @Override public GlobalDataManager.DataObservationConnection connect() { return this; }
        @Override public Object identity() { return session; }

        @Override public long subscribe(DataKey<?> key, Runnable changed, Consumer<String> resync) {
            if (KEY.key.equals(key.key)) {
                this.changed = changed;
                this.resync = resync;
                int count = registrations.incrementAndGet();
                if (count == 1 && firstRegistrationGate != null) firstRegistrationGate.pause();
                if (count > 1) registeredAgain.countDown();
                return count;
            }
            if (otherRegistrationGate != null) otherRegistrationGate.pause();
            return 100;
        }

        @Override public void unsubscribe(long id) { if (id == 1) unsubscribed.countDown(); }

        @Override public <T> DataSnapshot<T> read(DataKey<T> key) {
            if (KEY.key.equals(key.key)) {
                int count = reads.incrementAndGet();
                if (count == 1 && readGate != null) readGate.pause();
                if (failure != null) throw failure;
            }
            return new DataSnapshot<>(false, null, 1, "test");
        }
    }
}
