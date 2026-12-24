package com.aether.sky.api;

import java.util.List;
import java.util.UUID;

/** Upgrade-derived progress and ranking, independent of world contents. */
public interface IslandGrowthService {
    record Rank(UUID island, long level, int position) {}
    Rank rank(UUID island);
    List<Rank> top(int count);
}
