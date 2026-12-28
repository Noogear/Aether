package com.aether.gameplay.teleport;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.gameplay.teleport.SafeTeleportService.Options;
import com.aether.gameplay.teleport.SafeTeleportService.Result;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

/** Movement policy, shared countdown frames and the ticker for one pending teleport. */
final class TeleportWarmup {
    private static final Component[] FRAMES = IntStream.rangeClosed(1, 600)
            .mapToObj(TeleportWarmup::seconds).toArray(Component[]::new);

    static Component frame(int ticks) {
        int tenths = Math.ceilDiv(ticks, 2);
        return tenths <= FRAMES.length ? FRAMES[tenths - 1] : seconds(tenths);
    }

    private static Component seconds(int tenths) {
        return Component.text((tenths / 10) + "." + (tenths % 10) + "s", NamedTextColor.GOLD);
    }

    final Location origin;
    final Options options;
    final CompletableFuture<Result> ready = new CompletableFuture<>();
    volatile @Nullable Registration ticker;
    int left;

    TeleportWarmup(Location origin, Options options) {
        this.origin = origin;
        this.options = options;
        left = options.warmupTicks() - firstDelay(options.warmupTicks());
    }

    boolean moved(Location now) {
        if (origin.getWorld() != now.getWorld()) return true;
        if (!options.cancelOnMove()) return false;
        double dx = now.getX() - origin.getX(), dz = now.getZ() - origin.getZ();
        return Math.abs(now.getY() - origin.getY()) > 0.2 || (dx * dx + dz * dz) > 0.04;
    }

    static int firstDelay(int ticks) { return (ticks - 1) % 5 + 1; }

    void complete(Result result) {
        if (ticker != null) ticker.close();
        ready.complete(result);
    }
}
