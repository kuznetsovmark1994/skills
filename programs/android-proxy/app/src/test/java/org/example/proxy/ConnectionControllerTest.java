package org.example.proxy;

import static org.junit.Assert.*;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class ConnectionControllerTest {
    private static ConnectionController.Session session(AtomicInteger closes) {
        return new ConnectionController.Session() {
            public void close() { closes.incrementAndGet(); }
            public void reconnect() {}
        };
    }
    private static class Queue implements java.util.concurrent.Executor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        public void execute(Runnable r) { tasks.add(r); }
        void drain() { while (!tasks.isEmpty()) tasks.remove().run(); }
    }

    @Test public void duplicateStartsOwnOneSessionAndDuplicateStopsCloseOnce() {
        Queue q = new Queue();
        AtomicInteger opens = new AtomicInteger(), closes = new AtomicInteger();
        ConnectionController c = new ConnectionController(q, () -> {
            opens.incrementAndGet(); return session(closes);
        }, () -> {});
        c.start(); c.start(); q.drain();
        assertEquals(1, opens.get());
        assertEquals(ConnectionController.State.RUNNING, c.state());
        c.stop(); c.stop(); q.drain();
        assertEquals(1, closes.get());
        assertEquals(ConnectionController.State.STOPPED, c.state());
    }

    @Test public void networkHandoverKeepsTheSameTunSession() {
        Queue q = new Queue();
        AtomicInteger opens = new AtomicInteger(), closes = new AtomicInteger(), reconnects = new AtomicInteger();
        ConnectionController c = new ConnectionController(q, () -> {
            opens.incrementAndGet(); return new ConnectionController.Session() {
                public void close() { closes.incrementAndGet(); }
                public void reconnect() { reconnects.incrementAndGet(); }
            };
        }, () -> {});
        c.start(); q.drain(); c.reconnect(); q.drain();
        assertEquals(1, opens.get()); assertEquals(0, closes.get()); assertEquals(1, reconnects.get());
        assertEquals(ConnectionController.State.RUNNING, c.state());
        c.close(); q.drain(); assertEquals(1, closes.get());
    }

    @Test public void failedHandoverKeepsTunCapturedUntilExplicitStop() {
        Queue q = new Queue(); AtomicInteger closes = new AtomicInteger(), opens = new AtomicInteger();
        ConnectionController c = new ConnectionController(q, () -> {
            opens.incrementAndGet();
            return new ConnectionController.Session() {
                public void close() { closes.incrementAndGet(); }
                public void reconnect() throws Exception { throw new Exception("test handover failure"); }
            };
        }, () -> {});
        c.start(); q.drain(); c.reconnect(); q.drain();
        assertEquals(ConnectionController.State.ERROR, c.state());
        assertEquals(1, opens.get()); assertEquals(0, closes.get());
        c.stop(); q.drain(); assertEquals(1, closes.get());
    }

    @Test public void failedStartIsVisibleAndCanBeRetried() {
        Queue q = new Queue(); AtomicInteger attempts = new AtomicInteger();
        ConnectionController c = new ConnectionController(q, () -> {
            if (attempts.getAndIncrement() == 0) throw new Exception("test failure");
            return session(new AtomicInteger());
        }, () -> {});
        c.start(); q.drain(); assertEquals(ConnectionController.State.ERROR, c.state());
        c.start(); q.drain(); assertEquals(ConnectionController.State.RUNNING, c.state());
    }

    @Test public void stopDuringSetupCannotPublishRunningOrRetainItsSession() throws Exception {
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1), proceed = new CountDownLatch(1);
        AtomicInteger closes = new AtomicInteger(), runningEvents = new AtomicInteger();
        ConnectionController[] holder = new ConnectionController[1];
        ConnectionController c = new ConnectionController(executor, () -> {
            entered.countDown();
            if (!proceed.await(3, TimeUnit.SECONDS)) throw new Exception("test timeout");
            return session(closes);
        }, () -> { if (holder[0].state() == ConnectionController.State.RUNNING) runningEvents.incrementAndGet(); });
        holder[0] = c;
        try {
            c.start(); assertTrue(entered.await(3, TimeUnit.SECONDS));
            c.stop(); proceed.countDown();
            executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertEquals(1, closes.get()); assertEquals(0, runningEvents.get());
            assertEquals(ConnectionController.State.STOPPED, c.state());
        } finally { proceed.countDown(); c.close(); executor.shutdown(); }
    }

    @Test public void handoverQueuedBeforeStopCannotResurrectTheTunnel() {
        Queue q = new Queue(); AtomicInteger opens = new AtomicInteger();
        ConnectionController c = new ConnectionController(q, () -> {
            opens.incrementAndGet(); return session(new AtomicInteger());
        }, () -> {});
        c.start(); q.drain(); c.reconnect(); c.stop(); q.drain();
        assertEquals(1, opens.get()); assertEquals(ConnectionController.State.STOPPED, c.state());
    }
}
