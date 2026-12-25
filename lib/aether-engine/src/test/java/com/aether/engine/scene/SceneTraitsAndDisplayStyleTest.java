package com.aether.engine.scene;

import org.bukkit.inventory.EquipmentSlot;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.item.Items;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.Allay;
import org.bukkit.entity.Armadillo;
import org.bukkit.entity.Axolotl;
import org.bukkit.entity.Bat;
import org.bukkit.entity.Bee;
import org.bukkit.entity.Cat;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Enderman;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Fox;
import org.bukkit.entity.Ghast;
import org.bukkit.entity.Panda;
import org.bukkit.entity.Piglin;
import org.bukkit.entity.PolarBear;
import org.bukkit.entity.Pose;
import org.bukkit.entity.PufferFish;
import org.bukkit.entity.Shulker;
import org.bukkit.entity.Sniffer;
import org.bukkit.entity.Spellcaster;
import org.bukkit.entity.Strider;
import org.bukkit.entity.Vex;
import org.bukkit.entity.Wolf;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link EntityStatePatch} static dimensions, fluent builder pure-NBT / overlay request
 * assembly, native modifier factories (including the allowlisted {@code Blaze} {@code VarHandle}),
 * {@link EntityStatePatch#compileBatchAsync}, and {@link DisplayStyle} MC 26.3 metadata diffing.
 */
final class SceneTraitsAndDisplayStyleTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void staticDimensionsBuilderRequestsBlazeVarHandleAndEmptyBatchAsyncWorkLockFree() throws Exception {
        EntityStatePatch.Dimensions foxAdult = EntityStatePatch.defaultDimensions(EntityType.FOX);
        EntityStatePatch.Dimensions foxBaby = EntityStatePatch.defaultDimensions(EntityType.FOX, true);
        assertTrue(foxAdult.width() > 0.0F && foxAdult.height() > 0.0F && foxAdult.eyeHeight() > 0.0F);
        assertEquals(foxAdult.eyeHeight() * 0.5F, foxBaby.eyeHeight(), 1e-4F);

        EntityStatePatch.Dimensions playerDims = EntityStatePatch.defaultDimensions(EntityType.PLAYER);
        assertEquals(1.62F, playerDims.eyeHeight(), 0.05F);
        EntityStatePatch emptyAllay = EntityStatePatch.empty(EntityType.ALLAY);
        assertTrue(emptyAllay.eyeHeight() > 0.0F && emptyAllay.width() > 0.0F);

        List<String> warnings = new ArrayList<>();
        EntityStatePatch.Builder baseCat = EntityStatePatch.builder(EntityType.CAT)
                .nbt("variant", "minecraft:ragdoll")
                .nbt(Map.of("CollarColor", 14))
                .baby(true)
                .silent(true)
                .invulnerable(true)
                .onWarning(warnings::add);
        EntityStatePatch.Builder stretchCat = EntityStatePatch.builder(EntityType.CAT)
                .configure(Cat.class, cat -> {
                    cat.setLyingDown(true);
                    cat.setHeadUp(true);
                })
                .pose(Pose.SITTING);

        EntityStatePatch.CompileRequest baseReq = baseCat.toRequest();
        assertEquals(EntityType.CAT, baseReq.entityType());
        assertEquals("minecraft:ragdoll", baseReq.nbt().get("variant"));
        assertEquals(14, baseReq.nbt().get("CollarColor"));
        assertEquals(true, baseReq.nbt().get("IsBaby"));
        assertEquals(-24_000, baseReq.nbt().get("Age"));
        assertEquals(true, baseReq.nbt().get("Silent"));
        assertEquals(true, baseReq.nbt().get("Invulnerable"));
        assertNull(baseReq.overlayNbt());

        EntityStatePatch.CompileRequest overlayReq = stretchCat.toOverlayRequest(baseCat);
        assertEquals(baseReq.nbt(), overlayReq.nbt());
        assertNotNull(overlayReq.overlayNbt());
        assertNotNull(overlayReq.overlayCustomizer());
        assertNotNull(overlayReq.warningSink());

        EntityStatePatch.Builder wrongType = EntityStatePatch.builder(EntityType.FOX);
        assertThrows(IllegalArgumentException.class, () -> wrongType.toOverlayRequest(baseCat));

        // Compatible native modifiers construct cleanly; mismatched species fail fast
        EntityStatePatch.CompileRequest nativeReq = EntityStatePatch.builder(EntityType.BLAZE)
                .pose(Pose.STANDING)
                .livingFlags(true, false, true)
                .blazeCharged(true)
                .toRequest();
        assertNotNull(nativeReq.customizer());
        assertNotNull(EntityStatePatch.builder(EntityType.CREAKING).creakingActive(true).toRequest().customizer());
        assertNotNull(EntityStatePatch.builder(EntityType.ARMADILLO).armadilloState(Armadillo.State.SCARED).toRequest().customizer());
        assertThrows(IllegalArgumentException.class, () -> EntityStatePatch.builder(EntityType.BLAZE).creakingActive(true));
        assertThrows(IllegalArgumentException.class, () -> EntityStatePatch.builder(EntityType.BLAZE).armadilloState(Armadillo.State.SCARED));

        EntityDataAccessor<Byte> blazeFlags = NativeEntityModifiers.blazeDataFlagsAccessor();
        assertNotNull(blazeFlags);
        assertEquals(EntityDataSerializers.BYTE, blazeFlags.serializer());
        assertTrue(blazeFlags.id() >= 16);

        Plugin stubPlugin = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class}, (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "TestPlugin";
                    case "isEnabled" -> true;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        try (ResourceScope scope = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
            AetherScheduler scheduler = new AetherScheduler(stubPlugin, scope);
            var owner = UUID.randomUUID();
            var guest = UUID.randomUUID();
            var route = new VirtualInteraction.EntityRoute(scheduler, EquipmentSlot.HAND,
                    (id, kind) -> kind != VirtualInteraction.Kind.ATTACK || owner.equals(id),
                    (player, event) -> {});
            assertTrue(route.accepts(owner, VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND));
            assertTrue(route.accepts(guest, VirtualInteraction.Kind.INTERACT, EquipmentSlot.HAND));
            org.junit.jupiter.api.Assertions.assertFalse(route.accepts(guest, VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND));
            org.junit.jupiter.api.Assertions.assertFalse(route.accepts(owner, VirtualInteraction.Kind.INTERACT, EquipmentSlot.OFF_HAND));
            var emptyBatch = EntityStatePatch.compileBatchAsync(scheduler, null, List.of());
            assertTrue(emptyBatch.isDone());
            assertTrue(emptyBatch.get().isEmpty());
        }
    }

    @Test
    void displayStyleEncodesAndDiffsGlowingBrightnessShadowCullingAndDelayWithZeroDefaultOverhead() {
        ItemStack gem = CraftItemStack.asBukkitMirror(
                new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY)
        );
        SceneSpec.ItemNode plain = SceneSpec.ItemNode.floating(gem);
        List<Packet<? super ClientGamePacketListener>> plainSpawn = new ArrayList<>();
        SceneMetadataCodec.appendSpawnPackets(8501, UUID.randomUUID(), 0.0, 64.0, 0.0, 0.0F, 0.0F, plain, plainSpawn);
        ClientboundSetEntityDataPacket plainMeta = assertInstanceOf(ClientboundSetEntityDataPacket.class, plainSpawn.get(1));
        assertNull(findDataValue(plainMeta, SceneMetadataCodec.ID_ENTITY_FLAGS));
        assertNull(findDataValue(plainMeta, SceneMetadataCodec.ID_DISPLAY_BRIGHTNESS));
        assertNull(findDataValue(plainMeta, SceneMetadataCodec.ID_DISPLAY_GLOW_COLOR));
        assertEquals(0, findDataValue(plainMeta, SceneMetadataCodec.ID_DISPLAY_INTERP_START));

        DisplayStyle fancy = DisplayStyle.DEFAULT
                .withGlowing(true)
                .withFullBright()
                .withShadow(0.6F, 0.75F)
                .withCullingBox(2.5F, 3.0F)
                .withGlowColor(0x00FFAA)
                .withInterpolationDelay(2);
        SceneSpec.ItemNode styled = plain.withDisplayStyle(fancy);

        ClientboundSetEntityDataPacket upDiff = SceneMetadataDiff.buildMetadataDiffPacket(8501, plain, styled);
        assertNotNull(upDiff);
        assertEquals(ActorAppearance.ENTITY_FLAG_GLOWING, findDataValue(upDiff, SceneMetadataCodec.ID_ENTITY_FLAGS));
        assertEquals(2, findDataValue(upDiff, SceneMetadataCodec.ID_DISPLAY_INTERP_START));
        assertEquals(new Brightness(15, 15).pack(), findDataValue(upDiff, SceneMetadataCodec.ID_DISPLAY_BRIGHTNESS));
        assertEquals(0.6F, findDataValue(upDiff, SceneMetadataCodec.ID_DISPLAY_SHADOW_RADIUS));
        assertEquals(0.75F, findDataValue(upDiff, SceneMetadataCodec.ID_DISPLAY_SHADOW_STRENGTH));
        assertEquals(2.5F, findDataValue(upDiff, SceneMetadataCodec.ID_DISPLAY_WIDTH));
        assertEquals(3.0F, findDataValue(upDiff, SceneMetadataCodec.ID_DISPLAY_HEIGHT));
        assertEquals(0x00FFAA, findDataValue(upDiff, SceneMetadataCodec.ID_DISPLAY_GLOW_COLOR));

        ClientboundSetEntityDataPacket resetDiff = SceneMetadataDiff.buildMetadataDiffPacket(8501, styled, plain);
        assertNotNull(resetDiff);
        assertEquals((byte) 0, findDataValue(resetDiff, SceneMetadataCodec.ID_ENTITY_FLAGS));
        assertEquals(Display.NO_BRIGHTNESS_OVERRIDE, findDataValue(resetDiff, SceneMetadataCodec.ID_DISPLAY_BRIGHTNESS));
        assertEquals(DisplayStyle.NO_GLOW_COLOR, findDataValue(resetDiff, SceneMetadataCodec.ID_DISPLAY_GLOW_COLOR));
        assertEquals(0.0F, findDataValue(resetDiff, SceneMetadataCodec.ID_DISPLAY_WIDTH));
        assertEquals(0.0F, findDataValue(resetDiff, SceneMetadataCodec.ID_DISPLAY_HEIGHT));
        assertNull(SceneMetadataDiff.buildMetadataDiffPacket(8501, styled, styled));
    }

    @Test
    void allPetSpeciesTraitCustomizersComposeCleanlyViaPaperApiAndNativeModifiers() {
        List<EntityStatePatch.CompileRequest> speciesRequests = List.of(
                EntityStatePatch.builder(EntityType.ALLAY).configure(Allay.class, Allay::startDancing).toRequest(),
                EntityStatePatch.builder(EntityType.ARMADILLO).armadilloState(Armadillo.State.ROLLING).toRequest(),
                EntityStatePatch.builder(EntityType.CAT).configure(Cat.class, c -> { c.setLyingDown(true); c.setHeadUp(true); }).toRequest(),
                EntityStatePatch.builder(EntityType.FOX).configure(Fox.class, f -> {
                    f.setSitting(true);
                    f.setCrouching(true);
                    f.setInterested(true);
                    f.setLeaping(true);
                    f.setSleeping(true);
                }).toRequest(),
                EntityStatePatch.builder(EntityType.BEE).configure(Bee.class, b -> b.setHasNectar(true)).toRequest(),
                EntityStatePatch.builder(EntityType.CREEPER).configure(Creeper.class, c -> c.setPowered(true)).toRequest(),
                EntityStatePatch.builder(EntityType.SNIFFER).pose(Pose.SNIFFING)
                        .configure(Sniffer.class, s -> s.setState(Sniffer.State.SNIFFING)).toRequest(),
                EntityStatePatch.builder(EntityType.PANDA).configure(Panda.class, p -> {
                    p.setSitting(true);
                    p.setSneezing(true);
                    p.setRolling(true);
                    p.setOnBack(true);
                }).toRequest(),
                EntityStatePatch.builder(EntityType.AXOLOTL).configure(Axolotl.class, a -> a.setPlayingDead(true)).toRequest(),
                EntityStatePatch.builder(EntityType.PUFFERFISH).configure(PufferFish.class, p -> p.setPuffState(2)).toRequest(),
                EntityStatePatch.builder(EntityType.SHULKER).configure(Shulker.class, s -> s.setPeek(0.55F)).toRequest(),
                EntityStatePatch.builder(EntityType.ENDERMAN).configure(Enderman.class, e -> {
                    e.setScreaming(true);
                    e.setHasBeenStaredAt(true);
                }).toRequest(),
                EntityStatePatch.builder(EntityType.EVOKER).configure(Spellcaster.class, s -> s.setSpell(Spellcaster.Spell.FANGS)).toRequest(),
                EntityStatePatch.builder(EntityType.BLAZE).blazeCharged(true).toRequest(),
                EntityStatePatch.builder(EntityType.GHAST).configure(Ghast.class, g -> g.setCharging(true)).toRequest(),
                EntityStatePatch.builder(EntityType.VEX).configure(Vex.class, v -> v.setCharging(true)).toRequest(),
                EntityStatePatch.builder(EntityType.PIGLIN).configure(Piglin.class, p -> p.setDancing(true)).toRequest(),
                EntityStatePatch.builder(EntityType.CREAKING).creakingActive(true).toRequest(),
                EntityStatePatch.builder(EntityType.BAT).configure(Bat.class, b -> b.setAwake(false)).toRequest(),
                EntityStatePatch.builder(EntityType.POLAR_BEAR).configure(PolarBear.class, p -> p.setStanding(true)).toRequest(),
                EntityStatePatch.builder(EntityType.STRIDER).configure(Strider.class, s -> s.setShivering(true)).toRequest(),
                EntityStatePatch.builder(EntityType.WOLF).configure(Wolf.class, w -> w.setInterested(true)).toRequest()
        );
        assertEquals(22, speciesRequests.size());
        for (EntityStatePatch.CompileRequest req : speciesRequests) {
            assertNotNull(req.customizer());
        }
    }

    private static @Nullable Object findDataValue(ClientboundSetEntityDataPacket packet, int id) {
        for (DataValue<?> entry : packet.packedItems()) {
            if (entry.id() == id) return entry.value();
        }
        return null;
    }
}
