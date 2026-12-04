package com.android.server.globaldata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import androidx.test.platform.app.InstrumentationRegistry;
import com.oem.globaldata.ipc.IEventListener;
import com.oem.globaldata.ipc.Wire;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class EventHubTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder(
            InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir());

    private static final String OWNER = "com.example.owner";
    private static final int UID = 10001;
    private static final AccessController.Resource TOPIC = new AccessController.Resource(
            AccessController.EVENT, Wire.USER_DE, 0, OWNER, "events." + OWNER + "/READY");

    private boolean denyNextIdentityCheck;
    private EventHub hub;

    @Before public void setUp() throws IOException {
        AccessController acl = new AccessController(temp.newFolder(), new AccessController.Identities() {
            @Override public boolean platformSigned(int uid) { return false; }
            @Override public String signature(String name, int user) { return "a".repeat(64); }
            @Override public String signatureInAnyUser(String name) { return signature(name, 0); }
            @Override public boolean userUnlocked(int user) { return true; }
            @Override public Integer installedAppFlags(String name, int uid, int user) { return 0; }

            @Override public String[] packagesForUid(int uid) {
                if (denyNextIdentityCheck) {
                    denyNextIdentityCheck = false;
                    return new String[0];
                }
                return new String[]{OWNER};
            }
        });
        hub = new EventHub(acl, Runnable::run);
    }

    @Test public void failedCallbackWithMissingDeathLinkDoesNotInterruptDelivery() {
        List<String> delivered = new ArrayList<>();
        List<String> attempts = new ArrayList<>();
        // 让实际遍历到的第一个监听失败，测试不依赖 ConcurrentHashMap 的遍历顺序。
        Callback callback = event -> {
            String epoch = event.getString(Wire.EPOCH);
            attempts.add(epoch);
            if (attempts.size() == 1) throw new RemoteException("listener unavailable");
            delivered.add(epoch);
        };
        Listener first = subscribe(callback);
        Listener second = subscribe(callback);

        assertEquals(Wire.OK, hub.publish(UID, TOPIC, "first"));
        assertEquals(List.of("first", "first"), attempts);
        assertEquals(List.of("first"), delivered);
        assertEquals(1, first.unlinks + second.unlinks);
        assertEquals(Wire.OK, hub.publish(UID, TOPIC, "second"));
        assertEquals(List.of("first", "first", "second"), attempts);
        assertEquals(List.of("first", "second"), delivered);
    }

    @Test public void revokedSubscriptionWithMissingDeathLinkDoesNotInterruptDelivery() {
        List<String> delivered = new ArrayList<>();
        Callback callback = event -> delivered.add(event.getString(Wire.EPOCH));
        Listener first = subscribe(callback);
        Listener second = subscribe(callback);

        // 模拟投递期间第一个订阅者失去授权，后续订阅者仍通过检查。
        denyNextIdentityCheck = true;
        assertEquals(Wire.OK, hub.publish(UID, TOPIC, "first"));
        assertEquals(List.of("first"), delivered);
        assertEquals(1, first.unlinks + second.unlinks);
        assertEquals(Wire.OK, hub.publish(UID, TOPIC, "second"));
        assertEquals(List.of("first", "second"), delivered);
    }

    @Test public void deathCleanupAndRepeatedRemovalUnlinkOnlyOnce() {
        Listener listener = new Listener(event -> { throw new AssertionError("removed listener called"); });
        long id = hub.add(UID, TOPIC, listener);
        assertTrue(id > 0);
        hub.remove(id, UID + 1);
        assertEquals(0, listener.unlinks);

        listener.deathRecipient.binderDied();
        hub.remove(id, UID);
        listener.deathRecipient.binderDied();
        assertEquals(1, listener.unlinks);
        assertEquals(Wire.OK, hub.publish(UID, TOPIC, "after death"));
    }

    private Listener subscribe(Callback callback) {
        Listener listener = new Listener(callback);
        assertTrue(hub.add(UID, TOPIC, listener) > 0);
        return listener;
    }

    private interface Callback {
        void onEvent(Bundle event) throws RemoteException;
    }

    private static final class Listener extends IEventListener.Stub {
        private final Callback callback;
        IBinder.DeathRecipient deathRecipient;
        int unlinks;

        Listener(Callback callback) { this.callback = callback; }

        @Override public void onEvent(Bundle event) throws RemoteException { callback.onEvent(event); }

        @Override public void linkToDeath(IBinder.DeathRecipient recipient, int flags) {
            deathRecipient = recipient;
        }

        @Override public boolean unlinkToDeath(IBinder.DeathRecipient recipient, int flags) {
            assertSame(deathRecipient, recipient);
            unlinks++;
            throw new NoSuchElementException("death link already removed");
        }
    }
}
