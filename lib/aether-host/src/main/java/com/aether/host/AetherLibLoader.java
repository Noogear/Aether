package com.aether.host;

import io.papermc.paper.plugin.loader.PluginClasspathBuilder;
import io.papermc.paper.plugin.loader.PluginLoader;
import io.papermc.paper.plugin.loader.library.impl.MavenLibraryResolver;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Paper 26.3 {@link PluginLoader} resolving AetherLib's managed runtime libraries from Maven Central
 * (versions generated directly from {@code gradle/libs.versions.toml} to prevent drift).
 */
public final class AetherLibLoader implements PluginLoader {

    private static final String LIBRARIES_RESOURCE = "/aether-libraries.txt";

    @Override
    public void classloader(PluginClasspathBuilder classpathBuilder) {
        MavenLibraryResolver resolver = new MavenLibraryResolver();
        resolver.addRepository(new RemoteRepository.Builder(
                "central", "default", MavenLibraryResolver.MAVEN_CENTRAL_DEFAULT_MIRROR
        ).build());
        for (String coordinate : loadCoordinates()) {
            resolver.addDependency(new Dependency(new DefaultArtifact(coordinate), null));
        }
        classpathBuilder.addLibrary(resolver);
    }

    static List<String> loadCoordinates() {
        try (InputStream in = AetherLibLoader.class.getResourceAsStream(LIBRARIES_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource: " + LIBRARIES_RESOURCE);
            }
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            List<String> coords = new ArrayList<>();
            for (String line : content.split("\\R")) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                    coords.add(trimmed);
                }
            }
            return List.copyOf(coords);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading " + LIBRARIES_RESOURCE, ex);
        }
    }
}
