package com.aether.engine.fx;

import com.aether.engine.particle.ParticleFx;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** Bundled platform {@link ParticleFx} burst specification with headless-safe material data support. */
public record ParticleBurstSpec(
        ParticleFx.ParticleSpec spec,
        ParticleFx.BurstStyle style,
        @Nullable Material deferredMaterial
) {
    public ParticleBurstSpec {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(style, "style");
        if (deferredMaterial != null) {
            var dataType = spec.particle().getDataType();
            if (spec.data() != null || dataType != BlockData.class && dataType != ItemStack.class) {
                throw new IllegalArgumentException("Invalid deferred material for " + spec.particle());
            }
        }
    }

    public ParticleBurstSpec withViewRadius(double radius) {
        return new ParticleBurstSpec(spec.withViewRadius(radius), style, deferredMaterial);
    }

    public ParticleFx.ParticleSpec resolvedSpec() {
        if (deferredMaterial == null || Bukkit.getServer() == null) return spec;
        Object data = spec.particle().getDataType() == BlockData.class
                ? deferredMaterial.createBlockData() : ItemStack.of(deferredMaterial);
        return new ParticleFx.ParticleSpec(spec.particle(), data, spec.viewRadius(), spec.priority());
    }
}
