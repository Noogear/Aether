package com.aether.pets.app.pet;

import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.cooldown.SessionCooldown;
import org.bukkit.GameMode;
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-player runtime state stored in {@code SessionRegistry} under {@code aetherpets:pet_session}.
 */
final class PetSessionState {

    final SessionCooldown combat = new SessionCooldown();
    final SessionCooldown debounce = new SessionCooldown();
    final AtomicReference<@Nullable ActivePetImpl> activePet = new AtomicReference<>();
    final AtomicReference<@Nullable GameMode> gameMode = new AtomicReference<>();
    final AtomicReference<@Nullable RespawnReason> respawn = new AtomicReference<>();
    final Refresh checkingPermissions = new Refresh();
    volatile boolean showOthers;

    boolean endCombat(AtomicBoolean hidden) {
        if (!hidden.get() || combat.active()) return false;
        hidden.set(false);
        // A hit racing with the end of the old timer must keep the watch active.
        if (combat.active()) hidden.set(true);
        return true;
    }

    // Only the End return can finish on a world switch without a subsequent post-respawn event.
    @Nullable RespawnReason onWorldSwitch() {
        return respawn.getAndUpdate(reason -> reason == RespawnReason.END_PORTAL ? null : reason);
    }

    void onTeleport(PlayerTeleportEvent event) {
        if (respawn.get() != RespawnReason.END_PORTAL) return;
        if (event.isCancelled() || event.getFrom().getWorld() == event.getTo().getWorld()) {
            respawn.compareAndSet(RespawnReason.END_PORTAL, null);
        }
    }

    static @Nullable PetSessionState findState(SessionRegistry sessions, SessionKey<PetSessionState> key, UUID ownerUuid) {
        AetherSession s = sessions.find(ownerUuid);
        return s != null ? s.get(key) : null;
    }

    static @Nullable ActivePetImpl livePet(SessionRegistry sessions, SessionKey<PetSessionState> key, UUID ownerUuid) {
        PetSessionState st = findState(sessions, key, ownerUuid);
        return st != null ? st.activePet.get() : null;
    }

    static int activeCount(SessionRegistry sessions, SessionKey<PetSessionState> key) {
        int count = 0;
        for (AetherSession s : sessions.onlineSnapshot()) {
            PetSessionState st = s.get(key);
            if (st != null && st.activePet.get() != null) count++;
        }
        return count;
    }

    static List<ActivePetImpl> liveInstances(SessionRegistry sessions, SessionKey<PetSessionState> key) {
        List<ActivePetImpl> out = new ArrayList<>();
        for (AetherSession s : sessions.onlineSnapshot()) {
            PetSessionState st = s.get(key);
            ActivePetImpl pet = st != null ? st.activePet.get() : null;
            if (pet != null) out.add(pet);
        }
        return out;
    }

    @Nullable ActivePetImpl detach() {
        respawn.set(null);
        checkingPermissions.cancel();
        showOthers = false;
        gameMode.set(null);
        return activePet.getAndSet(null);
    }
}
