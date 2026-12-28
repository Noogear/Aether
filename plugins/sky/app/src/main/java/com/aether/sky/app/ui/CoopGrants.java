package com.aether.sky.app.ui;

import com.aether.core.math.UnitParser;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.TemplateHierarchy;

import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

final class CoopGrants {
    private static final Set<String> OPTIONS = Set.of("owner", "team", "notify");

    private CoopGrants() {}

    static void policy(IslandData data, String option, String value) {
        if (!OPTIONS.contains(option)) throw new SkyProblem("errors.invalid");
        String key = "coop." + option;
        switch (value) {
            case "on" -> data.meta().put(key, "true");
            case "off" -> data.meta().put(key, "false");
            case "default" -> data.meta().remove(key);
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    static void grant(String[] args, UUID actor, UUID id, IslandData data,
                      SkyConfig.Limits limits, int cap, Predicate<UUID> online) {
        if (data.members().containsKey(id) || data.bans().contains(id)) throw new SkyProblem("errors.coop");
        long now = System.currentTimeMillis();
        var existing = data.coops().get(id);
        boolean active = existing != null && existing.expires() > now;
        if (!active && full(data, cap, now)) {
            throw new SkyProblem("errors.coop-full");
        }
        if (args.length == 2 && "+30m".equals(args[1])) {
            if (!active || existing.expires() == Long.MAX_VALUE) throw new SkyProblem("errors.duration");
            checkRank(data, actor, id, existing.template());
            requireOnline(data, id, existing, online);
            long expires = existing.expires() + 1_800_000L;
            if (expires < now || expires - now > limits.maxCoopDays() * 86_400_000L) throw new SkyProblem("errors.duration");
            data.coops().put(id, existing.revise(expires, existing.template()));
            return;
        }
        create(args, actor, id, data, limits, online, now);
    }

    private static boolean full(IslandData data, int cap, long now) {
        return data.coops().values().stream().filter(c -> c.expires() > now).count() >= cap;
    }

    private static void create(String[] args, UUID actor, UUID id, IslandData data, SkyConfig.Limits limits,
                               Predicate<UUID> online, long now) {
        String template = args.length > 3 ? args[3] : "coop";
        checkRank(data, actor, id, template);
        var policy = limits.coop().resolve(data.meta());
        boolean logout = logout(args);
        long expiry = expiry(args.length > 1 ? args[1] : "30m", now, limits.maxCoopDays());
        var grant = new IslandData.Coop(expiry, logout, template, actor, now, policy.ownerOffline(), policy.teamOffline());
        requireOnline(data, id, grant, online);
        data.coops().put(id, grant);
    }

    private static void requireOnline(IslandData data, UUID target, IslandData.Coop grant, Predicate<UUID> online) {
        if (grant.logout() && !online.test(target) || grant.revokeOwnerOffline() && !online.test(data.owner())
                || grant.revokeTeamOffline() && data.members().keySet().stream().noneMatch(online)) {
            throw new SkyProblem("errors.online");
        }
    }

    private static void checkRank(IslandData data, UUID actor, UUID target, String template) {
        if (!data.templates().containsKey(template)) throw new SkyProblem("errors.template");
        PermissionCommands.checkLadder(TemplateHierarchy.checkSuperior(
                data.priority(actor), data.priority(target), data.requireTemplate(template).priority()));
    }

    private static boolean logout(String[] args) {
        if (args.length <= 2) return false;
        if (args.length > 4 || !"true".equals(args[2]) && !"false".equals(args[2])) throw new SkyProblem("errors.invalid");
        return Boolean.parseBoolean(args[2]);
    }

    static long expiry(String duration, long now, int maxDays) {
        if ("0".equals(duration) || "0m".equals(duration)) return Long.MAX_VALUE;
        try {
            long ms = UnitParser.parseDuration(duration).toMillis();
            if (ms < 1000 || ms > maxDays * 86_400_000L) throw new SkyProblem("errors.duration");
            return Math.addExact(now, ms);
        } catch (IllegalArgumentException | ArithmeticException ex) {
            throw new SkyProblem("errors.duration");
        }
    }
}
