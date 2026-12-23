package com.aether.pets.app.storage;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.player.PlayerDataCodec;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.config.PetsCoreConfig;
import org.jspecify.annotations.Nullable;

import com.aether.pets.api.PetUserData.Slot;
import com.aether.pets.api.PetUserData.Equipment;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * {@link PlayerDataCodec} persisting {@link PetUserData} and scoped equipment payloads via {@link DatabasePool}.
 */
public final class PetDatabaseCodec implements PlayerDataCodec<PetUserData> {

    private record UserRow(
            String username,
            String selectedPetId,
            PetUserData.Preferences preferences
    ) {}

    private record EquipRow(Slot slot, Equipment equipment) {}

    private final DatabasePool pool;
    private final Supplier<PetsCoreConfig.SettingsConfig> settingsSupplier;
    private final PetMigrations sql;

    public PetDatabaseCodec(DatabasePool pool, Supplier<PetsCoreConfig.SettingsConfig> settingsSupplier) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.settingsSupplier = Objects.requireNonNull(settingsSupplier, "settingsSupplier");
        this.sql = new PetMigrations(pool);
    }

    /** Runs pending schema migrations for {@code AetherPets} on {@code pool}. */
    public void migrate() { sql.migrate(pool); }

    public PetTransfers transfers() { return new PetTransfers(pool, sql, this); }

    @Override
    public @Nullable PetUserData load(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        String uuidText = playerId.toString();
        PetMode fallbackMode = settingsSupplier.get().defaultMode();
        return pool.read(session -> loadInternal(session, playerId, uuidText, fallbackMode));
    }

    @Override
    public PetUserData createDefault(UUID playerId, String playerName) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(playerName, "playerName");
        PetsCoreConfig.SettingsConfig defaults = settingsSupplier.get();
        PetUserData.Preferences prefs = new PetUserData.Preferences(
                defaults.defaultEnabled(),
                null,
                defaults.defaultNicknameVisible(),
                false,
                defaults.defaultMode(),
                false
        );
        return new PetUserData(playerId, playerName, defaults.defaultPet(), prefs, Map.of());
    }

    @Override
    public void saveBatch(List<DirtyEntry<PetUserData>> batch) {
        if (batch.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        pool.writeTransactionVoid(session ->
                session.batch(sql.upsertUser, batch, (params, entry) -> bindUserRow(params, entry, now)));
    }

    private @Nullable PetUserData loadInternal(
            SqlSession session, UUID playerId, String uuidText, PetMode fallbackMode
    ) {
        UserRow user = session.queryOne(
                sql.selectUser,
                params -> params.setString(1, uuidText),
                row -> readUserRow(row, fallbackMode)
        );
        var equipMap = equipment(session, uuidText);
        if (user == null && equipMap.isEmpty()) return null;
        var defaults = user == null ? createDefault(playerId, "") : null;
        if (user == null) user = new UserRow("", defaults.selectedPetId(), defaults.preferences());
        return new PetUserData(playerId, user.username(), user.selectedPetId(), user.preferences(), equipMap);
    }

    Map<Slot, Equipment> equipment(SqlSession session, String uuid) {
        List<EquipRow> rows = session.queryList(sql.selectEquipment,
                p -> p.setString(1, uuid),
                row -> new EquipRow(new Slot(row.getString(1), row.getString(2)),
                        new Equipment(row.getString(3), row.getBoolean(4), row.getString(5))));
        Map<Slot, Equipment> equipment = new LinkedHashMap<>();
        for (EquipRow row : rows) equipment.put(row.slot(), row.equipment());
        return equipment;
    }

    private static UserRow readUserRow(SqlRow row, PetMode fallbackMode) {
        PetMode mode = PetMode.parse(row.getString(7));
        PetUserData.Preferences prefs = new PetUserData.Preferences(
                row.getBoolean(3),
                row.nullableString(4),
                row.getBoolean(5),
                row.getBoolean(6),
                mode != null ? mode : fallbackMode,
                row.getBoolean(8), mode != null
        );
        return new UserRow(row.getString(1), row.getString(2), prefs);
    }

    private static void bindUserRow(SqlParams params, DirtyEntry<PetUserData> entry, long nowMs) {
        PetUserData data = entry.data();
        PetUserData.Preferences prefs = data.preferences();
        params.setString(1, entry.playerId().toString())
                .setString(2, data.username())
                .setString(3, data.selectedPetId())
                .setBoolean(4, prefs.enabled())
                .setString(5, prefs.nickname())
                .setBoolean(6, prefs.nicknameVisible())
                .setBoolean(7, prefs.randomOnRespawn())
                .setString(8, prefs.explicitMode() ? prefs.mode().id() : "")
                .setBoolean(9, prefs.hideOthers())
                .setLong(10, nowMs);
    }

}
