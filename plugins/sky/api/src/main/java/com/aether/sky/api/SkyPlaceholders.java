package com.aether.sky.api;

import com.aether.engine.text.CompiledNamespace;
import org.jspecify.annotations.Nullable;

import java.util.function.Function;

/** Shared parsers for add-on resolvers. Resolvers read published data only. */
public final class SkyPlaceholders {
    private SkyPlaceholders() {}

    /** Resolves a value from the viewer's membership, including offline membership. */
    public static CompiledNamespace.ValueResolver member(SkyService sky, String missing, Function<Island, String> value) {
        return player -> {
            var island = player == null ? null : sky.member(player.getUniqueId());
            return island == null ? missing : value.apply(island);
        };
    }

    /** Resolves one field from a one-based rank. */
    @FunctionalInterface
    public interface RankedValue {
        @Nullable String get(int rank, String field);
    }

    /** Matches a positive rank followed by an underscore and a nonempty field. */
    public static CompiledNamespace.ParamValueResolver ranked(RankedValue resolver) {
        return (viewer, suffix) -> {
            int split = suffix.indexOf('_');
            if (split <= 0 || split > 10 || split + 1 == suffix.length()) return null;
            long rank = 0;
            for (int i = 0; i < split; i++) {
                int digit = suffix.charAt(i) - '0';
                if (digit < 0 || digit > 9) return null;
                rank = rank * 10 + digit;
            }
            if (rank == 0 || rank > Integer.MAX_VALUE) return null;
            return resolver.get((int) rank, suffix.substring(split + 1));
        };
    }
}
