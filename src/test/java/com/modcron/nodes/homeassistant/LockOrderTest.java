// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Logger;
import com.modcron.node.TriggerHost;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The clock's tick holds the node's lock and asks whether the flow is busy; the flow's refusals
 * take the busy lock and ask whether the node is not connected. Taken in opposite orders they
 * would hold each other for good. This runs both at once, many times, and must finish.
 */
class LockOrderTest {

  @Test
  void theTickAndTheFlowsRefusalsNeverHoldEachOther() throws Exception {
    HomeAssistantIn node = new HomeAssistantIn();
    Logger quiet =
        new Logger() {
          public void debug(String m) {}

          public void info(String m) {}

          public void warn(String m) {}

          public void error(String m, Throwable c) {}
        };
    @SuppressWarnings("unchecked")
    TriggerHost<HomeAssistantIn.Config> host =
        (TriggerHost<HomeAssistantIn.Config>)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {TriggerHost.class},
                (proxy, method, args) ->
                    switch (method.getName()) {
                      case "now" -> Instant.now();
                      case "log" -> quiet;
                      default -> null;
                    });
    Field h = HomeAssistantIn.class.getDeclaredField("host");
    h.setAccessible(true);
    h.set(node, host);
    Field lockField = HomeAssistantIn.class.getDeclaredField("lock");
    lockField.setAccessible(true);
    Object lock = lockField.get(node);
    Method dropped = HomeAssistantIn.class.getDeclaredMethod("dropped", TriggerHost.class);
    dropped.setAccessible(true);
    Method clear = HomeAssistantIn.class.getDeclaredMethod("clearAlarmIfNotBusy");
    clear.setAccessible(true);

    AtomicBoolean failed = new AtomicBoolean();
    CountDownLatch done = new CountDownLatch(2);
    Thread tick =
        Thread.ofPlatform()
            .daemon()
            .start(
                () -> {
                  try {
                    for (int i = 0; i < 200_000; i++) {
                      synchronized (lock) {
                        clear.invoke(node);
                      }
                    }
                  } catch (ReflectiveOperationException e) {
                    failed.set(true);
                  }
                  done.countDown();
                });
    Thread refusals =
        Thread.ofPlatform()
            .daemon()
            .start(
                () -> {
                  try {
                    for (int i = 0; i < 200_000; i++) {
                      dropped.invoke(node, host);
                    }
                  } catch (ReflectiveOperationException e) {
                    failed.set(true);
                  }
                  done.countDown();
                });
    assertThat(done.await(60, TimeUnit.SECONDS)).as("both finished, neither holds the other").isTrue();
    assertThat(failed.get()).isFalse();
    tick.join();
    refusals.join();
  }
}
