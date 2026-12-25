package com.aether.engine.registry;

import com.aether.core.config.YamlCodec;
import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistryKey;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.item.CustomItemProvider;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogElements.BodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.InputDisplay;
import com.aether.engine.ui.view.dialog.DialogTemplate;

/**
 * Standard {@link RegistryKey} definitions aggregated for {@code lib:aether-engine}.
 */
public final class EngineRegistries {

    public static final RegistryKey<CustomItemProvider> ITEM_PROVIDER = ItemRegistry.PROVIDER_KEY;
    public static final RegistryKey<ItemSpec> ITEM_SPEC = ItemRegistry.SPEC_KEY;
    public static final RegistryKey<CustomBlockProvider> BLOCK_PROVIDER = BlockRegistry.PROVIDER_KEY;
    public static final RegistryKey<YamlCodec<? extends ViewTemplate>> VIEW_MODE = ViewTemplates.MODE_KEY;
    public static final RegistryKey<YamlCodec<? extends BodyDisplay>> DIALOG_BODY_CODEC = DialogTemplate.BODY_CODEC_KEY;
    public static final RegistryKey<YamlCodec<? extends InputDisplay>> DIALOG_INPUT_CODEC = DialogTemplate.INPUT_CODEC_KEY;

    private EngineRegistries() {}

    /** Ensures all standard engine registries exist inside {@code hub}. */
    public static void registerDefaults(RegistryHub hub) {
        hub.getOrCreate(ITEM_PROVIDER);
        hub.getOrCreate(ITEM_SPEC);
        hub.getOrCreate(BLOCK_PROVIDER);
        hub.getOrCreate(VIEW_MODE);
        hub.getOrCreate(DIALOG_BODY_CODEC);
        hub.getOrCreate(DIALOG_INPUT_CODEC);
    }
}
