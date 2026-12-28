package com.aether.sky.addon.warps;

import com.aether.core.config.YamlCodec;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record WarpConfig(int visitCooldownMinutes, Directory directory, Fees fees, VisitFee visit,
                  Sponsor sponsor, Signs signs, Shortcut shortcut) {
    record Directory(boolean published, int inactiveDays, boolean hideLocked, boolean showRestricted,
                     int favoriteWeight, int onlineBonus, int descriptionLength, Map<String, Material> categories,
                     Set<Material> blacklist) {
        static final Directory DEFAULT = new Directory(true, 0, true, true, 5, 10, 100, Map.of(), Set.of());
        Directory {
            categories = Map.copyOf(categories);
            blacklist = Set.copyOf(blacklist);
            for (var category : categories.entrySet()) {
                checkId(category.getKey(), 16);
                var material = category.getValue();
                if (material == Material.AIR || blacklist.contains(material) || (Bukkit.getServer() != null && !material.isItem())) {
                    throw new IllegalArgumentException("Invalid category icon " + material);
                }
            }
        }
        boolean active(SkyService sky, UUID id, long now) {
            return inactiveDays == 0 || sky.lastActiveAt(id) >= now - inactiveDays * 86_400_000L;
        }
        String category(String raw) {
            String id = raw.strip().toLowerCase(Locale.ROOT);
            if (!id.isEmpty() && !categories.containsKey(id)) throw new SkyProblem("addons.warp-category");
            return id;
        }
    }

    record Fees(long create, long rename, long move, long icon, long description) {
        static final Fees FREE = new Fees(0, 0, 0, 0, 0);
        long cost(@Nullable Warp old, Warp next) {
            var b = next.listing();
            if (old == null) return Math.addExact(create, Math.addExact(b.icon().isEmpty() ? 0 : icon,
                    b.description().isEmpty() ? 0 : description));
            var a = old.listing();
            long fee = old.spot().equals(next.spot()) ? 0 : move;
            if (!a.label().equals(b.label())) fee = Math.addExact(fee, rename);
            if (!a.icon().equals(b.icon())) fee = Math.addExact(fee, icon);
            if (!a.description().equals(b.description())) fee = Math.addExact(fee, description);
            return fee;
        }
    }

    record VisitFee(boolean enabled, long maximum, boolean bank, int taxPpm) {
        static final VisitFee DEFAULT = new VisitFee(true, Long.MAX_VALUE, true, 50_000);
        long checked(long amount) {
            if (amount < 0 || amount > maximum || (!enabled && amount != 0)) throw new SkyProblem("addons.warp-cost");
            return amount;
        }
        long price(Warp warp) { return enabled ? checked(warp.listing().price()) : 0; }
    }

    record Tier(String id, int hours, long cost) {
        Tier { checkId(id, 32); }
    }

    record Sponsor(int slots, int maxHours, boolean deduplicate, List<Tier> tiers) {
        static final Sponsor DEFAULT = new Sponsor(3, 168, true, List.of(new Tier("day", 24, 1000)));
        Sponsor {
            tiers = List.copyOf(tiers);
            Set<String> ids = new HashSet<>();
            for (Tier tier : tiers) {
                if (!ids.add(tier.id) || tier.hours > maxHours) throw new IllegalArgumentException("Invalid tier " + tier.id);
            }
            if (slots > 0 && tiers.isEmpty()) throw new IllegalArgumentException("Missing sponsor tiers");
        }

        Tier tier(String id) {
            for (Tier tier : tiers) if (tier.id.equalsIgnoreCase(id)) return tier;
            throw new SkyProblem("errors.invalid");
        }

        long until(long previous, long now, Tier tier) {
            long until = Math.addExact(Math.max(previous, now), tier.hours * 3_600_000L);
            if (until > now + maxHours * 3_600_000L) throw new SkyProblem("addons.warp-duration", maxHours);
            return until;
        }
    }

    record Signs(boolean enabled, String header) {
        static final Signs DEFAULT = new Signs(true, "[SkyWarp]");
    }

    record Shortcut(boolean enabled, String primary, List<String> aliases) {
        static final Shortcut DEFAULT = new Shortcut(true, "pwarp", List.of("pw"));
        Shortcut {
            aliases = List.copyOf(aliases);
            checkId(primary, 32);
            aliases.forEach(id -> checkId(id, 32));
            if (aliases.contains(primary) || Set.copyOf(aliases).size() != aliases.size()) {
                throw new IllegalArgumentException("Conflicting warp shortcut labels");
            }
        }
    }

    private static void checkId(String id, int max) {
        if (id.length() > max || !id.matches("[a-z0-9_-]+")) throw new IllegalArgumentException("Invalid warp key " + id);
    }

    private static final YamlCodec<Long> MONEY = YamlCodec.longRange(0, Long.MAX_VALUE);
    private static final YamlCodec<Material> MATERIAL = YamlCodec.enumOf(Material.class);
    private static final YamlCodec<Material> CATEGORY = YamlCodec.mapping("Expected category", r -> r.req("icon", MATERIAL));
    private static final YamlCodec<Directory> DIRECTORY = YamlCodec.mapping("Expected directory settings", r -> new Directory(
            r.opt("allow-public-warps", YamlCodec.BOOL, true),
            r.opt("inactive-hide-days", YamlCodec.intRange(0, 36500), 0),
            r.opt("hide-locked-from-public", YamlCodec.BOOL, true),
            r.opt("show-restricted-in-public", YamlCodec.BOOL, true),
            r.opt("favorite-weight", YamlCodec.intRange(0, 1_000_000), 5),
            r.opt("online-owner-bonus", YamlCodec.intRange(0, 1_000_000), 10),
            r.opt("description-max-length", YamlCodec.intRange(1, 256), 100),
            r.opt("categories", YamlCodec.mapOf(CATEGORY), Map.of()),
            Set.copyOf(r.opt("icon-blacklist", YamlCodec.listOf(MATERIAL), List.of()))));
    private static final YamlCodec<Fees> FEES = YamlCodec.record(
            MONEY.optional("create-warp-cost", 0L), MONEY.optional("rename-warp-cost", 0L),
            MONEY.optional("move-warp-cost", 0L), MONEY.optional("set-icon-warp-cost", 0L),
            MONEY.optional("set-desc-warp-cost", 0L), Fees::new);
    private static final YamlCodec<VisitFee> VISIT = YamlCodec.record(
            YamlCodec.BOOL.optional("enabled", true), MONEY.optional("max-cost", Long.MAX_VALUE),
            YamlCodec.BOOL.optional("deposit-to-island-bank", true),
            YamlCodec.intRange(0, 999_999).optional("tax-ppm", 50_000), VisitFee::new);
    private static final YamlCodec<Tier> TIER = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.required("id"), YamlCodec.intRange(1, 8760).required("hours"),
            MONEY.required("cost"), Tier::new);
    private static final YamlCodec<Sponsor> SPONSOR = YamlCodec.record(
            YamlCodec.intRange(0, 45).optional("slots", 3),
            YamlCodec.intRange(1, 87600).optional("max-total-hours-per-warp", 168),
            YamlCodec.BOOL.optional("deduplicate-sponsored", true),
            YamlCodec.listOf(TIER).optional("tiers", Sponsor.DEFAULT.tiers), Sponsor::new);
    static final YamlCodec<WarpConfig> CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 10080).optional("visit-cooldown-minutes", 30),
            DIRECTORY.optional("directory", Directory.DEFAULT),
            FEES.optional("costs", Fees.FREE), VISIT.optional("visit-fee", VisitFee.DEFAULT),
            SPONSOR.optional("sponsor", Sponsor.DEFAULT),
            YamlCodec.record(YamlCodec.BOOL.optional("enabled", true),
                    YamlCodec.NON_BLANK_STRING.optional("header-trigger", Signs.DEFAULT.header),
                    Signs::new).optional("signs", Signs.DEFAULT),
            YamlCodec.record(YamlCodec.BOOL.optional("enabled", true),
                    YamlCodec.NON_BLANK_STRING.optional("primary", Shortcut.DEFAULT.primary),
                    YamlCodec.STRING_LIST.optional("aliases", Shortcut.DEFAULT.aliases),
                    Shortcut::new).optional("global-shortcut", Shortcut.DEFAULT),
            WarpConfig::new);
}
