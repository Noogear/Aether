package com.aether.sky.app;

import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.world.BorderService;
import net.kyori.adventure.key.Key;
import org.bukkit.GameMode;
import org.bukkit.WeatherType;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Per-player border, flight, and climate state tracked in {@code SessionRegistry}. */
final class SkyPresenceState {
    private static final Key FLIGHT_HUD = Key.key("aethersky", "flight");

    volatile @Nullable Player player;
    @Nullable UUID borderIsland;
    int borderSize;
    @Nullable String borderColor;
    boolean flight;
    boolean climate;
    @Nullable String timeMode;
    @Nullable String weatherMode;
    final Refresh refresh = new Refresh();
    final AtomicBoolean loadingPos = new AtomicBoolean();

    void apply(SkyRuntime sky, BorderService borders, HudArbitrator hud, Player target, IslandData data, String worldKey) {
        var prefs = sky.storage().players().current(target).prefs();
        applyBorder(borders, target, data, prefs.border());
        if (prefs.flight() && sky.presence.canFly(target, data, worldKey)) {
            if (!target.getAllowFlight()) {
                flight = true;
                target.setAllowFlight(true);
                if (isAirborne(target)) target.setFlying(true);
            }
        } else {
            stopFlight(sky, hud, target);
        }
        if (sky.config.weather()) applyClimate(target, data);
    }

    void applyBorder(BorderService borders, Player target, IslandData data, String border) {
        var area = data.area;
        if ("off".equals(border)) {
            if (borderIsland != null) {
                borderIsland = null;
                borders.clear(target);
            }
            return;
        }
        if (!data.id.equals(borderIsland) || borderSize != area.sizeChunks() || !border.equals(borderColor)) {
            borderIsland = data.id;
            borderSize = area.sizeChunks();
            borderColor = border;
            borders.show(target, area.centerX(), area.centerZ(), area.diameter(),
                    BorderService.Color.valueOf(border.toUpperCase(Locale.ROOT)), 2, 5);
        }
    }

    void applyClimate(Player target, IslandData data) {
        climate = true;
        String nextTime = data.meta.getOrDefault("time", "auto");
        if (!nextTime.equals(timeMode)) {
            timeMode = nextTime;
            switch (nextTime) {
                case "day" -> target.setPlayerTime(6000, false);
                case "night" -> target.setPlayerTime(18000, false);
                default -> target.resetPlayerTime();
            }
        }
        String nextWeather = data.meta.getOrDefault("weather", "auto");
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
        if (borderIsland != null) {
            borderIsland = null;
            borders.clear(target);
        }
        if (climate) {
            climate = false;
            timeMode = null;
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
            hud.setActionBar(target.getUniqueId(), FLIGHT_HUD, 65, sky.message("flight"), 3000L);
        }
    }

    static boolean isAirborne(Player target) {
        return SpatialProbe.probePassability(target.getWorld(), NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getY() - 0.25), NumberConversions.floor(target.getZ()))
                == SpatialProbe.BlockPassability.PASSABLE;
    }
}
