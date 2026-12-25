package com.aether.pets.app.storage;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlDialect;
import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.gameplay.player.PlayerDataCodec;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.api.PetUserData.Equipment;
import com.aether.pets.api.PetUserData.Slot;
import com.aether.pets.app.config.PetsCoreConfig;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * {@link PlayerDataCodec} persisting {@link PetUserData}, scoped equipment rows, and atomic
 * physical transfer commits backed by {@link ItemTransferLedger}.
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
    private final ItemTransferLedger ledger;

    public PetDatabaseCodec(DatabasePool pool, Supplier<PetsCoreConfig.SettingsConfig> settingsSupplier) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.settingsSupplier = Objects.requireNonNull(settingsSupplier, "settingsSupplier");
        this.sql = new PetMigrations(pool);
        this.ledger = new ItemTransferLedger(pool, sql.operationsTable);
    }

    /** Runs pending schema migrations and freezes in-flight transfer rows for {@code AetherPets}. */
    public void migrate() {
        sql.migrate(pool, ledger);
    }

    /** Returns the shared {@link ItemTransferLedger} bound to this codec's operations table. */
    public ItemTransferLedger ledger() {
        return ledger;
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
        pool.writeTransactionVoid(session ->
                session.batch(sql.upsertUser, batch, (params, entry) -> bindUserRow(params, entry.playerId(), entry.data(), now)));
    }

    /** Reads the persisted equipment map for {@code playerId} asynchronously. */
    public CompletableFuture<Map<Slot, Equipment>> loadEquipmentAsync(UUID playerId) {
        return pool.readAsync(session -> equipment(session, playerId.toString()));
    }

    /**
     * Atomically swaps persisted equipment from {@code before} to {@code after}, verifying the
     * snapshot, consuming {@code withdrawal}, and issuing {@code READY} return entitlements.
     */
    public CompletableFuture<List<ItemTransferLedger.Ticket>> commitEquipment(
            PetUserData before, PetUserData after, @Nullable Slot targetSlot, @Nullable UUID withdrawal
    ) {
        return pool.writeAsync(session -> {
            UUID player = before.uuid();
            if (!player.equals(after.uuid())) {
                throw new IllegalArgumentException("Owner changed");
            }
            String uuidText = player.toString();
            lockOwnerIfPooled(session, before);
            if (!equipment(session, uuidText).equals(before.customEquipment())) {
                throw new IllegalStateException("Stale equipment snapshot");
            }
            verifyWithdrawal(session, before, after, targetSlot, withdrawal);
            issueReturns(session, before, after, targetSlot);
            replaceEquipment(session, uuidText, after.customEquipment());
            return ledger.queryReady(session, player);
        });
    }

    private void lockOwnerIfPooled(SqlSession session, PetUserData owner) {
        if (pool.dialect() == SqlDialect.SQLITE) {
            return;
        }
        long now = System.currentTimeMillis();
        session.update(sql.insertUserAnchor, params -> bindUserRow(params, owner.uuid(), owner, now));
        session.queryOne(sql.lockUser, params -> params.setString(1, owner.uuid().toString()), row -> row.getString(1));
    }

    private void verifyWithdrawal(
            SqlSession session, PetUserData before, PetUserData after,
            @Nullable Slot targetSlot, @Nullable UUID withdrawal
    ) {
        for (var entry : after.customEquipment().entrySet()) {
            Slot key = entry.getKey();
            Equipment item = entry.getValue();
            if (!item.withdrawn()) {
                continue;
            }
            boolean changed = key.equals(targetSlot) || !Objects.equals(item, before.customEquipment().get(key));
            if (!changed) {
                continue;
            }
            if (withdrawal == null) {
                throw new IllegalStateException("Missing or consumed withdrawal");
            }
            ledger.consumeWithdrawal(session, withdrawal, before.uuid(), key.pet(), key.name(), item.bytes());
        }
    }

    private void issueReturns(
            SqlSession session, PetUserData before, PetUserData after, @Nullable Slot targetSlot
    ) {
        for (var entry : before.customEquipment().entrySet()) {
            Slot key = entry.getKey();
            Equipment previous = entry.getValue();
            if (!previous.withdrawn()) {
                continue;
            }
            boolean changed = key.equals(targetSlot) || !Objects.equals(previous, after.customEquipment().get(key));
            if (changed) {
                ledger.issueReady(session, before.uuid(), key.pet(), key.name(), previous.bytes());
            }
        }
    }

    private void replaceEquipment(SqlSession session, String uuid, Map<Slot, Equipment> next) {
        session.update(sql.deleteEquipment, p -> p.setString(1, uuid));
        if (next.isEmpty()) {
            return;
        }
        session.batch(sql.insertEquipment, List.copyOf(next.entrySet()), (p, entry) ->
                p.setString(1, uuid).setString(2, entry.getKey().pet()).setString(3, entry.getKey().name())
                        .setString(4, entry.getValue().bytes()).setBoolean(5, entry.getValue().withdrawn())
                        .setString(6, entry.getValue().material()));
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
        if (user == null && equipMap.isEmpty()) {
            return null;
        }
        var defaults = user == null ? createDefault(playerId, "") : null;
        if (user == null) {
            user = new UserRow("", defaults.selectedPetId(), defaults.preferences());
        }
        return new PetUserData(playerId, user.username(), user.selectedPetId(), user.preferences(), equipMap);
    }

    Map<Slot, Equipment> equipment(SqlSession session, String uuid) {
        List<EquipRow> rows = session.queryList(sql.selectEquipment,
                p -> p.setString(1, uuid),
                row -> new EquipRow(new Slot(row.getString(1), row.getString(2)),
                        new Equipment(row.getString(3), row.getBoolean(4), row.getString(5))));
        Map<Slot, Equipment> equipment = new LinkedHashMap<>();
        for (EquipRow row : rows) {
            equipment.put(row.slot(), row.equipment());
        }
        return equipment;
    }

    private static UserRow readUserRow(SqlRow row, PetMode fallbackMode) {
        String rawMode = row.getString(7);
        PetMode mode;
        if (rawMode.isEmpty()) {
            mode = null;
        } else {
            mode = PetMode.parse(rawMode);
            if (mode == null) {
                throw new IllegalStateException("Corrupt persisted pet mode: '" + rawMode + "'");
            }
        }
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

    private static void bindUserRow(SqlParams params, UUID playerId, PetUserData data, long nowMs) {
        PetUserData.Preferences prefs = data.preferences();
        params.setString(1, playerId.toString())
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
