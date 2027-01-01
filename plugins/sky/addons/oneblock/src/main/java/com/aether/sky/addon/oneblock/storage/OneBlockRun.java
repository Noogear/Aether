package com.aether.sky.addon.oneblock.storage;

import com.aether.core.io.NamedLongState;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Stat;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.ProgressRecord;

import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Three independent container lifetimes share one run and one per-session account. */
public final class OneBlockRun {
    /** Internal OneBlock record {@code Snapshot}. */
    public record Snapshot(
            OneBlockRun source, String storage, boolean retired, UUID player, UUID island,
            byte[] profile, byte[] state, byte[] anchors, boolean inFlight
    ) {}

    public final OneBlockGame game;
    public final AtomicBoolean queued = new AtomicBoolean();
    private final OneBlockLiveProgress[] anchors;
    public volatile boolean retired;
    public volatile boolean assisting;
    public volatile @org.jspecify.annotations.Nullable Runnable removeGuardian;

    public void leave() {
        clearGuardian();
        freeze();
    }

    public void clearGuardian() {
        Runnable remove = removeGuardian;
        if (remove != null) remove.run();
        removeGuardian = null;
        guardian = null;
        helpers = null;
    }
    public volatile org.bukkit.entity.@org.jspecify.annotations.Nullable Entity guardian;
    public org.bukkit.entity.Entity @org.jspecify.annotations.Nullable [] helpers;

    public boolean owns(org.bukkit.entity.Entity mob) {
        if (guardian == mob) return true;
        var group = helpers;
        if (group != null) for (var helper : group) if (helper == mob) return true;
        return false;
    }

    private final UUID[] party = new UUID[3];

    public boolean admit(UUID player) {
        if (!game.on(OneBlockServices.Kind.ASSIST)) return false;
        for (int i = 0; i < game.rules.services.helpers; i++) {
            if (party[i] == null) party[i] = player;
            if (player.equals(party[i])) return true;
        }
        return false;
    }
    public volatile boolean urgent;

    public OneBlockRun(OneBlockGame game) {
        this.game = game;
        anchors = new OneBlockLiveProgress[]{
                new OneBlockLiveProgress(this, Role.OVERWORLD),
                new OneBlockLiveProgress(this, Role.NETHER),
                new OneBlockLiveProgress(this, Role.END)
        };
    }

    public OneBlockLiveProgress anchor(Role role) { return anchors[role.ordinal()]; }

    // Already paid encounters and materialized containers finish under their original revision.
    public boolean accepts(OneBlockPack next, OneBlockDecisions.Action action) {
        if (game.rules == next) return true;
        return switch (action) {
            case ABANDON, WAVE, PAID, CANCEL, COLLECT -> true;
            default -> false;
        };
    }

    public boolean mineable(OneBlockPack next, Role role) {
        return game.mineable(role) && (game.rules == next || game.inRealm(role) || anchor(role).containerStage() >= 0);
    }

    public boolean align(OneBlockPack next) {
        if (game.rules == next) return false;
        synchronized (game.account) {
            if (game.account.busy || game.rules == next) return false;
            boolean stopped = game.stopFuel();
            if (game.expedition != null) return stopped;
            for (OneBlockLiveProgress live : anchors) {
                if (live.containerStage() >= 0 && game.mineable(live.role)) return stopped;
            }
            game.adopt(next);
            refreshAnchors();
        }
        return true;
    }

    public void refreshAnchors() {
        for (var live : anchors) live.refreshIndex();
    }

    public void freeze() {
        for (OneBlockLiveProgress live : anchors) {
            live.syncContainerBlobIfDirty();
            live.freezeContainer();
        }
    }

    public boolean hasCargo() {
        for (OneBlockLiveProgress live : anchors) {
            live.syncContainerBlobIfDirty();
            byte[] content = live.containerBlob();
            if (content != null && content.length > 0) return true;
        }
        return false;
    }

    public void publish(OneBlockGame next) {
        boolean finished;
        synchronized (game.account) {
            boolean rebirth = game.rank() != next.rank();
            finished = game.get(Stat.BOSS) > 0 && next.get(Stat.BOSS) == 0;
            if (finished) java.util.Arrays.fill(party, null);
            game.publish(next);
            for (OneBlockLiveProgress live : anchors) {
                if (rebirth) live.setProgress(0, 0);
                else live.refreshIndex();
            }
        }
        if (finished) clearGuardian();
    }

    public Snapshot snapshot(OneBlockGame next) {
        for (OneBlockLiveProgress live : anchors) live.syncContainerBlobIfDirty();
        boolean reset;
        String storage;
        boolean wasRetired;
        boolean inFlight;
        ProgressRecord[] records = new ProgressRecord[anchors.length];
        NamedLongState.Snapshot playerSnap;
        NamedLongState.Snapshot runSnap;
        synchronized (game.account) {
            reset = next.rank() != game.rank();
            storage = next.rules.storage;
            wasRetired = retired;
            inFlight = next.expedition != null;
            for (int i = 0; i < anchors.length; i++) records[i] = anchors[i].snapshotDirect();
            playerSnap = next.playerSnapshot();
            runSnap = next.runSnapshot();
        }
        return new Snapshot(this, storage, wasRetired, game.player, game.island,
                playerSnap.encode(), runSnap.encode(), encodeAnchors(records, reset), inFlight);
    }

    private static byte[] encodeAnchors(ProgressRecord[] snapshot, boolean reset) {
        int length = 0;
        for (ProgressRecord record : snapshot) {
            byte[] blob = record.containerBlob();
            length += 20 + (reset || blob == null ? 0 : blob.length);
        }
        ByteBuffer data = ByteBuffer.allocate(length);
        for (ProgressRecord record : snapshot) {
            byte[] blob = reset ? null : record.containerBlob();
            data.putLong(reset ? 0 : record.minedCount()).putInt(reset ? 0 : record.stage());
            data.putInt(reset ? -1 : record.containerStage()).putInt(blob == null ? -1 : blob.length);
            if (blob != null) data.put(blob);
        }
        return data.array();
    }

    public void load(byte[] state, byte[] bytes) {
        game.restoreRun(state);
        game.adopt(game.rules);
        if (game.get(Stat.CYCLE) != game.rank()) {
            game.resetCycle();
            return;
        }
        ByteBuffer data = ByteBuffer.wrap(bytes);
        for (OneBlockLiveProgress live : anchors) {
            long mined = data.getLong();
            int stage = data.getInt();
            int container = data.getInt();
            int length = data.getInt();
            if (length > data.remaining() || length < -1 || container < -1 || container > stage) {
                throw new IllegalStateException("Invalid OneBlock anchor");
            }
            byte[] blob = length == -1 ? null : new byte[length];
            if (blob != null) data.get(blob);
            live.applyLoadedIfUntouched(new ProgressRecord(game.island, game.player, mined, stage, container, blob));
        }
        if (data.hasRemaining()) throw new IllegalStateException("Trailing OneBlock anchor data");
    }
}
