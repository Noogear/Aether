package com.aether.sky.app.ui;

import com.aether.sky.app.config.IslandEffects.Cue;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.TextParams;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.runtime.SkyRuntime;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/** A prompt belongs to a single connected player and may only be consumed once. */
final class CommandConfirmations {
    record Pending(@Nullable UUID island, boolean admin, CurrencyId currency, String token,
                   long deadline, Consumer<Player> action) {
        void validate(Player viewer, @Nullable UUID current, CurrencyId coin, long now) {
            if (now - deadline >= 0 || !currency.equals(coin) || !admin && !Objects.equals(current, island)) {
                throw new SkyProblem("errors.stale");
            }
            if (!viewer.hasPermission(admin ? "aethersky.admin" : "aethersky.use")) throw new SkyProblem("errors.command");
        }
    }

    private final SkyUi ui;
    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    private SessionKey<Pending> key;

    CommandConfirmations(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        sessions = sky.plugin.get(SessionRegistry.class);
    }

    void install(ResourceScope scope) {
        key = sessions.keys().register("aethersky:confirmation", null, null, false, scope);
    }

    private AetherSession current(Player viewer) {
        var session = sessions.findOnline(viewer);
        if (session == null) throw new SkyProblem("errors.stale");
        return session;
    }

    void arm(Player p, @Nullable UUID island, boolean admin, boolean danger, String title, Component info, Consumer<Player> action) {
        String token = UUID.randomUUID().toString();
        current(p).set(key, new Pending(island, admin, sky.currency(), token, System.nanoTime() + 45_000_000_000L, action));
        if (danger) sky.config().effects().play(sky.plugin, p, Cue.DANGER);
        ui.menus.open(p, danger ? "confirm-danger" : "confirm", Map.of("token", token, "title", title), TextParams.ofComponents(Map.of("dialog.detail", info)));
    }

    static Pending consume(AetherSession session, SessionKey<Pending> key, String token) {
        var pending = session.get(key);
        if (pending == null || !pending.token.equals(token) || !session.remove(key, pending)) {
            throw new SkyProblem("errors.stale");
        }
        return pending;
    }

    void submit(Player viewer, Map<String, String> args) {
        var pending = consume(current(viewer), key, args.getOrDefault("token", ""));
        var island = sky.member(viewer.getUniqueId());
        pending.validate(viewer, island == null ? null : island.id(), sky.currency(), System.nanoTime());
        pending.action.accept(viewer);
    }
}
