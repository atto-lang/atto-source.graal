package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A task that an actor starts runs in that turn; a task that yields gives up the carrier. */
@Timeout(30)
final class ActorTaskFirstTurnTest {
    private static ActorRuntime runtime(AtomicInteger entries) {
        return new ActorRuntime(IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(2, 2, 16, 16), turn -> {
                    entries.incrementAndGet();
                    turn.run();
                });
    }

    @Test
    void aStartedTaskRunsInTheTurnThatStartedIt() throws Exception {
        AtomicInteger entries = new AtomicInteger();
        List<Integer> at = new CopyOnWriteArrayList<>();
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        try (var runtime = runtime(entries)) {
            var ref = runtime.<String>spawnShared(() -> (message, context) -> {
                at.add(entries.get());
                context.runtime().startActorTask(resume -> {
                    at.add(entries.get());
                    order.add("task");
                    finished.countDown();
                    return OresScheduler.done(null);
                });
                order.add("receive returned");
            });
            ref.send("go");
            assertTrue(finished.await(10, TimeUnit.SECONDS), () -> "actor failure: " + ref.failure());
        }
        assertEquals(at.get(0), at.get(1), "the task's first turn needs no second dispatch");
        assertEquals(List.of("receive returned", "task"), order, "a start is never a nested call");
    }

    @Test
    void aYieldStillLeavesTheCarrier() throws Exception {
        AtomicInteger entries = new AtomicInteger();
        List<Integer> at = new CopyOnWriteArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        try (var runtime = runtime(entries)) {
            var ref = runtime.<String>spawnShared(() -> (message, context) ->
                    context.runtime().startActorTask(resume -> {
                        at.add(entries.get());
                        if (resume.initial()) return OresScheduler.cooperate();
                        finished.countDown();
                        return OresScheduler.done(null);
                    }));
            ref.send("go");
            assertTrue(finished.await(10, TimeUnit.SECONDS), () -> "actor failure: " + ref.failure());
        }
        assertEquals(2, at.size());
        assertTrue(at.get(1) > at.get(0), "the turn after a yield is a new dispatch: " + at);
    }
}
