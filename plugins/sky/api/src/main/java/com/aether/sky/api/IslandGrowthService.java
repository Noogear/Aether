package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.List;
import java.util.UUID;

/** Upgrade-derived progress and ranking, independent of world contents. */
@ThreadSafe
public interface IslandGrowthService {
    /** Special node keys shared by quota and modifier consumers. */
    String SIZE = "size";
    String FLIGHT = "island_fly";
    String BANK_CAPACITY = "bank_capacity_minor";
    String MACHINE_BOOST = "machine_boost";

    /** Ranking entry; {@code position == 0} indicates an unranked island. */
    record Rank(UUID island, long level, int position) {}

    Rank rank(UUID island);
    List<Rank> top(int count);
}
