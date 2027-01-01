package com.aether.engine.protocol;

import java.util.Locale;
import com.aether.core.kernel.ResourceScope.Registration;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateRecipesPacket;
import net.minecraft.network.protocol.game.ServerboundSetCreativeModeSlotPacket;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Packet-local item decoration. No live inventory or shared packet is ever modified. */
public final class ItemPacketOverlayService {
    /** Called from Netty. Resolve from immutable application snapshots only. */
    @FunctionalInterface
    public interface Projection {
        @Nullable String line(UUID viewer, @Nullable UUID world, @Nullable Locale locale, String vanillaId, int amount, boolean plain);
    }

    private static final String MARK = "aether.overlay.item";
    private static final String ABSENT = "aether.overlay.empty";
    // A packet label is a single leaf. It never needs mutable siblings or a visual-order cache.
    private record Label(TranslatableContents getContents) implements Component {
        @Override public Style getStyle() { return Style.EMPTY; }
        @Override public List<Component> getSiblings() { return List.of(); }
        @Override public FormattedCharSequence getVisualOrderText() { return Language.getInstance().getVisualOrder(this); }
    }

    private final AtomicReference<@Nullable Projection> projection = new AtomicReference<>();
    private final AtomicReference<@Nullable RecipeSyncObserver> observer = new AtomicReference<>();

    public Registration project(Projection renderer) { return register(projection, renderer); }
    public Registration observeRecipes(RecipeSyncObserver listener) { return register(observer, listener); }

    private static <T> Registration register(AtomicReference<@Nullable T> ref, T target) {
        if (!ref.compareAndSet(null, Objects.requireNonNull(target))) throw new IllegalStateException("Projection already bound");
        return () -> ref.compareAndSet(target, null);
    }

    boolean subscribed() { return projection.get() != null || observer.get() != null; }

    Object outbound(UUID viewer, @Nullable UUID world, @Nullable Locale locale, Object message) {
        if (message instanceof ClientboundUpdateRecipesPacket) {
            var listener = observer.get();
            if (listener != null) listener.sent(viewer);
            return message;
        }
        var renderer = projection.get();
        if (renderer == null) return message;
        return switch (message) {
            case ClientboundContainerSetSlotPacket slot -> {
                var lore = projectedLore(renderer, viewer, world, locale, slot.getItem());
                if (lore == null) yield slot;
                // SetSlot copies the stack in its constructor. Only decorate that private copy.
                var packet = new ClientboundContainerSetSlotPacket(
                        slot.getContainerId(), slot.getStateId(), slot.getSlot(), slot.getItem());
                packet.getItem().set(DataComponents.LORE, lore);
                yield packet;
            }
            case ClientboundSetPlayerInventoryPacket slot -> {
                var item = project(renderer, viewer, world, locale, slot.contents());
                yield item == slot.contents() ? slot : new ClientboundSetPlayerInventoryPacket(slot.slot(), item);
            }
            case ClientboundSetCursorItemPacket cursor -> {
                var item = project(renderer, viewer, world, locale, cursor.contents());
                yield item == cursor.contents() ? cursor : new ClientboundSetCursorItemPacket(item);
            }
            case ClientboundContainerSetContentPacket content -> content(renderer, viewer, world, locale, content);
            default -> message;
        };
    }

    ClientboundBundlePacket bundle(UUID viewer, @Nullable UUID world, @Nullable Locale locale, ClientboundBundlePacket bundle) {
        ArrayList<Packet<? super ClientGamePacketListener>> copy = null;
        int index = 0;
        for (var child : bundle.subPackets()) {
            Object next = outbound(viewer, world, locale, child);
            if (child != next && copy == null) {
                copy = new ArrayList<>();
                var initial = bundle.subPackets().iterator();
                for (int i = 0; i < index; i++) copy.add(initial.next());
            }
            if (copy != null) copy.add(gamePacket(next));
            index++;
        }
        return copy == null ? bundle : new ClientboundBundlePacket(copy);
    }

    @SuppressWarnings("unchecked")
    private static Packet<? super ClientGamePacketListener> gamePacket(Object child) {
        return (Packet<? super ClientGamePacketListener>) child;
    }

    private static Object content(Projection renderer, UUID viewer, @Nullable UUID world, @Nullable Locale locale, ClientboundContainerSetContentPacket msg) {
        var items = msg.items();
        ArrayList<ItemStack> copy = null;
        for (int i = 0; i < items.size(); i++) {
            var original = items.get(i);
            var next = project(renderer, viewer, world, locale, original);
            if (next == original) continue;
            if (copy == null) copy = new ArrayList<>(items);
            copy.set(i, next);
        }
        var carried = project(renderer, viewer, world, locale, msg.carriedItem());
        if (copy == null && carried == msg.carriedItem()) return msg;
        return new ClientboundContainerSetContentPacket(msg.containerId(), msg.stateId(), copy == null ? items : copy, carried);
    }

    private static ItemStack project(Projection renderer, UUID viewer, @Nullable UUID world, @Nullable Locale locale, ItemStack stack) {
        var lore = projectedLore(renderer, viewer, world, locale, stack);
        if (lore == null) return stack;
        var copy = stack.copy();
        copy.set(DataComponents.LORE, lore);
        return copy;
    }

    private static @Nullable ItemLore projectedLore(Projection renderer, UUID viewer, @Nullable UUID world, @Nullable Locale locale, ItemStack stack) {
        if (stack.isEmpty()) return null;
        var type = BuiltInRegistries.ITEM.getKey(stack.getItem());
        String label = renderer.line(viewer, world, locale, type.getPath(), stack.getCount(), stack.getComponentsPatch().isEmpty());
        if (label == null || label.isBlank()) return null;
        var lore = stack.get(DataComponents.LORE);
        if (lore != null && lore.lines().size() >= ItemLore.MAX_LINES) return null;
        var marker = new Label(new TranslatableContents(lore == null ? ABSENT : MARK, label, TranslatableContents.NO_ARGS));
        return lore == null || lore.lines().isEmpty() ? new ItemLore(List.of(marker)) : lore.withLineAdded(marker);
    }

    private static @Nullable String markerKey(Component line) {
        if (!(line.getContents() instanceof TranslatableContents text)) return null;
        String key = text.getKey();
        return MARK.equals(key) || ABSENT.equals(key) ? key : null;
    }

    /** The viewer can still return an older marked item after a settings reload. */
    static ServerboundSetCreativeModeSlotPacket clean(ServerboundSetCreativeModeSlotPacket packet) {
        var item = packet.itemStack();
        var lore = item.get(DataComponents.LORE);
        if (lore == null || lore.lines().isEmpty()) return packet;
        var lines = lore.lines();
        ArrayList<Component> kept = null;
        boolean absent = false;
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var key = markerKey(line);
            if (key != null) {
                absent |= ABSENT.equals(key);
                if (lines.size() == 1) return restored(packet, List.of(), absent);
                if (kept == null) {
                    kept = new ArrayList<>(lines.size() - 1);
                    for (int j = 0; j < i; j++) kept.add(lines.get(j));
                }
            } else if (kept != null) kept.add(line);
        }
        return kept == null ? packet : restored(packet, kept, absent);
    }

    private static ServerboundSetCreativeModeSlotPacket restored(
            ServerboundSetCreativeModeSlotPacket packet, List<Component> kept, boolean absent
    ) {
        var copy = packet.itemStack().copy();
        if (absent && kept.isEmpty()) copy.remove(DataComponents.LORE);
        else copy.set(DataComponents.LORE, kept.isEmpty() ? ItemLore.EMPTY : new ItemLore(kept));
        return new ServerboundSetCreativeModeSlotPacket(packet.slotNum(), copy);
    }
}
