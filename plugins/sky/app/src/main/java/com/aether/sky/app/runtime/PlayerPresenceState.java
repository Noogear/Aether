package com.aether.sky.app.runtime;

import java.util.UUID;
import com.aether.sky.api.Island;
import org.bukkit.Location;
import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.sky.app.permission.ActionTargetClassifier;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.world.BorderService;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.island.IslandData;
import net.kyori.adventure.key.Key;
import org.bukkit.GameMode;
import org.bukkit.WeatherType;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.Locale;

/** Per-player flight and climate state tracked in {@code SessionRegistry}. */
final class PlayerPresenceState {
    private static final Key FLIGHT_HUD = Key.key("aethersky", "flight");

    volatile @Nullable Player player;
    volatile boolean bypass;
    volatile boolean tracing;
    private @Nullable UUID lastWorld;
    private @Nullable UUID lastIsland;
    private double x, y, z;
    private @Nullable UUID spawnWorld;
    private @Nullable PlayerPose sampled;

    // Network observations never touch the world. COLUMN verifies the floor again on the owning region.
    synchronized void sample(PlayerSpatialService spatial, UUID id, WorldEntry world, @Nullable UUID island,
                             double px, double py, double pz) {
        if (sampled == null) sampled = new PlayerPose();
        boolean grounded = py > world.voidY() && spatial.readPose(id, sampled) && sampled.onGround()
                && world.uid().equals(sampled.worldId()) && px == sampled.x() && py == sampled.y() && pz == sampled.z();
        remember(world.uid(), island, px, py, pz, grounded);
    }

    synchronized void remember(UUID world, @Nullable UUID island, double px, double py, double pz, boolean grounded) {
        spawnWorld = island == null ? world : null;
        if (!grounded) return;
        lastWorld = world;
        lastIsland = island;
        x = px;
        y = py;
        z = pz;
    }

    synchronized @Nullable Location previous(Location current, @Nullable UUID expected) {
        if (!current.getWorld().getUID().equals(lastWorld) || !java.util.Objects.equals(lastIsland, expected)) return null;
        current.setX(x);
        current.setY(y);
        current.setZ(z);
        return current;
    }

    synchronized boolean leftSpawn(UUID world) {
        if (!world.equals(spawnWorld)) return false;
        spawnWorld = null;
        return true;
    }

    static void checkGliding(SkyRuntime sky, Player player, int x, int z) {
        if (player.isGliding() && !sky.gate.allow(player, player.getWorld(), x, z, ActionTargetClassifier.Key.ELYTRA_GLIDE)) {
            player.setGliding(false);
        }
    }

    boolean flight;
    boolean climate;
    int timeTicks = -2;
    @Nullable String weatherMode;
    final Refresh refresh = new Refresh();

    void apply(SkyRuntime sky, BorderService borders, HudArbitrator hud, Player target, IslandData data, String worldKey) {
        player = target;
        var prefs = sky.storage().players().current(target).prefs();
        applyBorder(borders, target, data, prefs.border(), sky.config.feedback());
        if (prefs.flight() && sky.presence.canFly(target, data, worldKey)) {
            if (!target.getAllowFlight()) {
                flight = true;
                target.setAllowFlight(true);
                if (isAirborne(target)) target.setFlying(true);
            }
        } else {
            stopFlight(sky, hud, target);
        }
        var features = sky.config.features();
        if (features.weather()) applyClimate(target, data, features);
        else resetClimate(target);
    }

    void applyBorder(BorderService borders, Player target, IslandData data, String border, SkyConfig.Feedback config) {
        var area = data.area();
        if ("off".equals(border)) {
            borders.clear(target);
            return;
        }
        borders.show(target, area.centerX(), area.centerZ(), area.diameter(),
                BorderService.Color.valueOf(border.toUpperCase(Locale.ROOT)), config.warningDistance(), config.warningTime());
    }

    void applyClimate(Player target, IslandData data, SkyConfig.Features features) {
        climate = true;
        int nextTime = switch (data.meta().getOrDefault("time", "auto")) {
            case "day" -> features.timeLockDayTicks();
            case "night" -> features.timeLockNightTicks();
            default -> -1;
        };
        if (timeTicks != nextTime) {
            timeTicks = nextTime;
            if (nextTime < 0) target.resetPlayerTime();
            else target.setPlayerTime(nextTime, false);
        }
        String nextWeather = data.meta().getOrDefault("weather", "auto");
        if (!nextWeather.equals(weatherMode)) {
            weatherMode = nextWeather;
            switch (nextWeather) {
                case "clear" -> target.setPlayerWeather(WeatherType.CLEAR);
                case "rain" -> target.setPlayerWeather(WeatherType.DOWNFALL);
                default -> target.resetPlayerWeather();
            }
        }
    }

    void leave(SkyRuntime sky, BorderService borders, HudArbitrator hud, Player target) {
        stopFlight(sky, hud, target);
        borders.clear(target);
        resetClimate(target);
    }

    private void resetClimate(Player target) {
        if (climate) {
            climate = false;
            timeTicks = -2;
            weatherMode = null;
            target.resetPlayerTime();
            target.resetPlayerWeather();
        }
    }

    void stopFlight(SkyRuntime sky, HudArbitrator hud, Player target) {
        if (!flight) return;
        flight = false;
        if (target.getGameMode() == GameMode.CREATIVE || target.getGameMode() == GameMode.SPECTATOR) return;
        boolean airborne = target.isFlying() || isAirborne(target);
        target.setFlying(false);
        target.setAllowFlight(false);
        if (airborne) {
            target.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 80, 0, true, false));
            sky.teleports.protectFall(target);
            hud.setActionBar(target, FLIGHT_HUD, 65, sky.message("flight"), 3000L);
        }
    }

    static boolean isAirborne(Player target) {
        return SpatialProbe.probePassability(target.getWorld(), NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getY() - 0.25), NumberConversions.floor(target.getZ()))
                == SpatialProbe.BlockPassability.PASSABLE;
    }
}
