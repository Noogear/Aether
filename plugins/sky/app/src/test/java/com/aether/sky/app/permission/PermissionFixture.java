package com.aether.sky.app.permission;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.storage.SkySchema;

import java.nio.file.Path;
import java.util.List;

/** Test server with the bundled policies and all three SkyBlock dimensions. */
public final class PermissionFixture {
    private PermissionFixture() {}

    public static IslandPermissions loaded(Path folder) {
        return loaded(folder, ProtectionRuleConfig.standard());
    }

    static IslandPermissions loaded(Path folder, ProtectionRuleConfig config) {
        var flags = create(config);
        try (var io = new BackgroundIoExecutor("access", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("index.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> flags.persist(schema, s));
        }
        return flags;
    }

    public static IslandPermissions create() {
        return create(ProtectionRuleConfig.standard());
    }

    private static IslandPermissions create(ProtectionRuleConfig config) {
        var files = new IslandPermissions.PolicyFiles(PermissionPolicyConfig.defaults(), config);
        return new IslandPermissions(() -> List.of("sky_islands", "sky_nether", "sky_end"), files);
    }
}
