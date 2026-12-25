package com.aether.pets.app.pet;

import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.common.CooldownStore;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-player runtime state stored in {@code SessionRegistry} under {@code aetherpets:pet_session}.
 */
final class PetSessionState {

    final UUID playerId;
    final AtomicReference<@Nullable ActivePetImpl> activePet = new AtomicReference<>();
    final AtomicReference<@Nullable GameMode> gameMode = new AtomicReference<>();
    final AtomicReference<@Nullable Object> combatCheck = new AtomicReference<>();
    final AtomicReference<@Nullable Player> respawning = new AtomicReference<>();
    final AtomicReference<@Nullable Player> checkingPermissions = new AtomicReference<>();
    volatile boolean showOthers;

    PetSessionState(UUID playerId) {
        this.playerId = playerId;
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

    static @Nullable ActivePetImpl detachState(PetSessionState state, CooldownStore cooldowns) {
        state.combatCheck.set(null);
        state.respawning.set(null);
        state.checkingPermissions.set(null);
        state.showOthers = false;
        state.gameMode.set(null);
        cooldowns.reset(state.playerId, PetVisibilityPolicy.COMBAT_HIDE_KEY);
        return state.activePet.getAndSet(null);
    }
}
