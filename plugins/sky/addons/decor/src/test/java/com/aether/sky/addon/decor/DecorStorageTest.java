package com.aether.sky.addon.decor;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.addon.decor.DecorPlugin.Action;
import com.aether.sky.addon.decor.DecorPlugin.Element;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class DecorStorageTest {
    @Test void editsAndBulkDeletesAreScopedAndTransactional(@TempDir Path folder) {
        var island = UUID.randomUUID();
        var other = UUID.randomUUID();
        try (var io = new BackgroundIoExecutor("decor-test", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("decor.db"), "decor"), io)) {
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE islands (id VARCHAR(36) PRIMARY KEY)");
                s.update("INSERT INTO islands VALUES(?),(?)", p -> p.setString(1, island.toString()).setString(2, other.toString()));
            });
            var store = new DecorStorage(pool, "elements", "islands");
            var guide = create(store, island, Action.TRAVEL);
            var text = create(store, island, Action.TEXT);
            var visitor = create(store, other, Action.TEXT);
            var edit = new Element(text.id(), island, text.spot(), Action.TEXT, "A".repeat(256), "", "", UUID.randomUUID());
            store.commit(text, edit).join();
            assertThrows(SkyProblem.class, () -> store.commit(text, visitor));
            assertThrows(CompletionException.class, () -> store.clear(island, false, 2).join());
            var after = read(pool, store);
            assertEquals(3, after.size());
            assertEquals(edit.label(), after.get(text.id()).label());
            assertEquals(guide.target(), after.get(guide.id()).target());
            assertEquals(guide.spot(), after.get(guide.id()).spot());
            store.clear(island, false, 1).join();
            assertEquals(Set.of(guide.id(), visitor.id()), read(pool, store).keySet());
            assertThrows(CompletionException.class, () -> store.commit(edit, null).join());
            store.commit(guide, null).join();
            create(store, island, Action.MENU);
            create(store, island, Action.INTRO);
            store.clear(island, true, 2).join();
            assertEquals(Set.of(visitor.id()), read(pool, store).keySet());
            pool.writeTransactionVoid(s -> store.reset(s, other));
            assertEquals(Map.of(), read(pool, store));
        }
    }

    private static Element create(DecorStorage storage, UUID island, Action action) {
        var spot = new IslandSpot("minecraft:overworld", 4.5, 65, -1.5, 90, 0);
        var created = new Element(UUID.randomUUID(), island, spot, action, "label", "Alex",
                action == Action.TRAVEL ? "warp:shop" : "", UUID.randomUUID());
        storage.commit(null, created).join();
        return created;
    }

    private static Map<UUID, Element> read(DatabasePool pool, DecorStorage store) {
        return pool.read(s -> {
            Map<UUID, Element> elements = new HashMap<>();
            store.load(s, element -> elements.put(element.id(), element));
            return elements;
        });
    }
}
