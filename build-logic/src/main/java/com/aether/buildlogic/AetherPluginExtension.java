package com.aether.buildlogic;

import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

/**
 * Type-safe DSL for {@code com.aether.plugin}.
 */
public interface AetherPluginExtension {
    Property<String> getPluginName();
    ListProperty<String> getBundleProjects();
    Property<String> getPaperApiVersion();
    Property<Boolean> getRequireFoliaSupported();
    Property<Boolean> getRequireAetherLib();
}
