package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import dev.oreslang.runtime.DurableActorStore.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ShardClaimFenceTest {
    @TempDir Path directory;

    @Test void sqliteTransferPrecedesKeyActivation() throws Exception {
        var file = directory.resolve("actors.db");
        try (var writer = SqliteDurableActorStore.open(file);
             var mover = SqliteDurableActorStore.open(file)) {
            transfer(writer, mover);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = AttoTestStores.DATABASE, matches = "jdbc:.+")
    void postgresTransferPrecedesKeyActivation() throws Exception {
        String schema = AttoTestStores.schema(directory);
        var database = AttoTestStores.database(schema);
        try {
            transfer(new AttoPostgresActorStoreV1(database), new AttoPostgresActorStoreV1(database));
        } finally {
            try (var db = database.getConnection(); var sql = db.createStatement()) {
                sql.execute("DROP SCHEMA " + schema.substring("postgres:".length()) + " CASCADE");
            }
        }
    }

    private static Snapshot snapshot(int n) {
        return new Snapshot(0, 0, "counter", n, new byte[] {(byte)n});
    }

    private static void transfer(SharedDurableActorStore writer, SharedDurableActorStore mover) {
        var key = new Address("tenant", "domain", "counter", "k");
        var lease = Duration.ofMinutes(1);
        var first = writer.share("tenant", "domain", "counter", "A", 1, lease, List.of()).claims().getFirst();
        assertTrue(writer.bootstrap(key, snapshot(0)));
        var actor = writer.activate(key, first);
        assertTrue(writer.enqueue(key, new Inbound("one", new byte[] {1})));
        assertTrue(writer.enqueue(key, new Inbound("two", new byte[] {2})));
        assertEquals(first, mover.share("tenant", "domain", "counter", "A", 1, lease, List.of()).claims().getFirst());
        writer.commitTurn(new Turn(key, actor.epoch(), 0, "one", snapshot(1),
                List.of(new Outbound("one/0", "idem", new byte[] {1}))));
        var late = new Turn(key, actor.epoch(), 1, "two", snapshot(2), List.of());

        // Same name, same shard, new claim. No successor has touched the key.
        var again = mover.share("tenant", "domain", "counter", "A", 1, lease, List.of(0)).claims().getFirst();
        assertTrue(again.epoch() > first.epoch());
        assertThrows(IllegalStateException.class, () -> writer.commitTurn(late));
        assertThrows(IllegalStateException.class, () -> writer.acknowledge(key, actor.epoch(), "one/0", "sent"));
        assertThrows(IllegalStateException.class, () -> writer.hibernate(key, actor.epoch()));
        assertThrows(IllegalStateException.class, () -> writer.activate(key, first));

        var renewed = writer.activate(key, again);
        mover.leave("tenant", "domain", "counter", "A");
        var waiting = new Turn(key, renewed.epoch(), 1, "two", snapshot(2), List.of());
        assertThrows(IllegalStateException.class, () -> writer.commitTurn(waiting));
        var replacement = mover.share("tenant", "domain", "counter", "B", 1, lease, List.of()).claims().getFirst();
        assertThrows(IllegalStateException.class, () -> writer.commitTurn(waiting));
        var next = mover.activate(key, replacement);
        assertArrayEquals(new byte[] {1}, next.snapshot().encodedState());
        assertEquals(List.of("two"), next.inbox().stream().map(Inbound::deliveryId).toList());
        assertEquals(List.of("one/0"), next.pendingOutbox().stream().map(Outbound::intentId).toList());
        assertTrue(mover.acknowledge(key, next.epoch(), "one/0", "sent"));
        mover.commitTurn(new Turn(key, next.epoch(), 1, "two", snapshot(2), List.of()));
        mover.leave("tenant", "domain", "counter", "B");
        // An explicit local reactivation gets a fresh key epoch.
        var local = writer.activate(key);
        assertTrue(local.inbox().isEmpty() && local.pendingOutbox().isEmpty());
        assertArrayEquals(new byte[] {2}, local.snapshot().encodedState());
        writer.hibernate(key, local.epoch());
    }
}
