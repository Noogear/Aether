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

import java.util.ArrayList;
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

    private record EquipRow(String playerUuid, String slotKey, String base64Bytes) {}

    private final DatabasePool pool;
    private final Supplier<PetsCoreConfig.SettingsConfig> settingsSupplier;
    private final String upsertUserSql;

    public PetDatabaseCodec(DatabasePool pool, Supplier<PetsCoreConfig.SettingsConfig> settingsSupplier) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.settingsSupplier = Objects.requireNonNull(settingsSupplier, "settingsSupplier");
        this.upsertUserSql = PetMigrations.upsertUserSql(pool.dialect());
    }

    /** Runs pending schema migrations for {@code AetherPets} on {@code pool}. */
    public static void migrate(DatabasePool pool) {
        Objects.requireNonNull(pool, "pool").migrate(PetMigrations.ALL);
    }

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
        List<EquipRow> equipRows = collectEquipmentRows(batch);
        pool.writeTransactionVoid(session -> {
            session.batch(upsertUserSql, batch, (params, entry) -> bindUserRow(params, entry, now));
            session.batch(PetMigrations.DELETE_EQUIPMENT_SQL, batch,
                    (params, entry) -> params.setString(1, entry.playerId().toString()));
            if (!equipRows.isEmpty()) {
                session.batch(PetMigrations.INSERT_EQUIPMENT_SQL, equipRows, (params, row) -> params
                        .setString(1, row.playerUuid())
                        .setString(2, row.slotKey())
                        .setString(3, row.base64Bytes()));
            }
        });
    }

    private static @Nullable PetUserData loadInternal(
            SqlSession session, UUID playerId, String uuidText, PetMode fallbackMode
    ) {
        UserRow user = session.queryOne(
                PetMigrations.SELECT_USER_SQL,
                params -> params.setString(1, uuidText),
                row -> readUserRow(row, fallbackMode)
        );
        if (user == null) {
            return null;
        }
        List<EquipRow> equipList = session.queryList(
                PetMigrations.SELECT_EQUIPMENT_SQL,
                params -> params.setString(1, uuidText),
                row -> new EquipRow(uuidText, row.getString(1), row.getString(2))
        );
        Map<String, String> equipMap = Map.of();
        if (!equipList.isEmpty()) {
            Map<String, String> mutable = new LinkedHashMap<>(equipList.size());
            for (EquipRow row : equipList) {
                mutable.put(row.slotKey(), row.base64Bytes());
            }
            equipMap = mutable;
        }
        return new PetUserData(playerId, user.username(), user.selectedPetId(), user.preferences(), equipMap);
    }

    private static UserRow readUserRow(SqlRow row, PetMode fallbackMode) {
        PetMode mode = PetMode.parse(row.getString(7));
        PetUserData.Preferences prefs = new PetUserData.Preferences(
                row.getBoolean(3),
                row.nullableString(4),
                row.getBoolean(5),
                row.getBoolean(6),
                mode != null ? mode : fallbackMode,
                row.getBoolean(8)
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
                .setString(8, prefs.mode().id())
                .setBoolean(9, prefs.hideOthers())
                .setLong(10, nowMs);
    }

    private static List<EquipRow> collectEquipmentRows(List<DirtyEntry<PetUserData>> batch) {
        List<EquipRow> rows = new ArrayList<>();
        for (DirtyEntry<PetUserData> entry : batch) {
            Map<String, String> equip = entry.data().customEquipment();
            if (equip.isEmpty()) {
                continue;
            }
            String uuidText = entry.playerId().toString();
            for (var slot : equip.entrySet()) {
                rows.add(new EquipRow(uuidText, slot.getKey(), slot.getValue()));
            }
        }
        return rows;
    }
}
