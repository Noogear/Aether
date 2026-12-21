package com.aether.gameplay.hook;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.cacheddata.CachedMetaData;
import net.luckperms.api.cacheddata.CachedPermissionData;
import net.luckperms.api.event.EventSubscription;
import net.luckperms.api.event.user.UserDataRecalculateEvent;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.platform.PlayerAdapter;
import net.luckperms.api.query.QueryOptions;
import net.luckperms.api.util.Tristate;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Package-private zero-reflection LuckPerms 5.5 backend for {@link PermissionService}.
 * Only classloaded when {@code ExternalHooks.LUCK_PERMS.isEnabled()} is true.
 */
final class LuckPermsBridge implements PermissionService.Backend {

    private static final Logger LOGGER = LoggerFactory.getLogger(LuckPermsBridge.class);

    private final LuckPerms api;
    private final PlayerAdapter<Player> playerAdapter;
    private final EventSubscription<UserDataRecalculateEvent> subscription;

    private LuckPermsBridge(LuckPerms api, Plugin owner, Consumer<UUID> onUserRecalculate) {
        this.api = api;
        this.playerAdapter = api.getPlayerAdapter(Player.class);
        this.subscription = api.getEventBus().subscribe(
                owner,
                UserDataRecalculateEvent.class,
                event -> onUserRecalculate.accept(event.getUser().getUniqueId())
        );
    }

    static PermissionService.@Nullable Backend tryCreate(Plugin owner, Consumer<UUID> onUserRecalculate) {
        try {
            return new LuckPermsBridge(LuckPermsProvider.get(), owner, onUserRecalculate);
        } catch (IllegalStateException ex) {
            LOGGER.warn("LuckPerms plugin enabled but API provider unavailable; falling back to Bukkit permissions", ex);
            return null;
        }
    }

    @Override public boolean isLuckPerms() { return true; }

    /**
     * Delegates directly to {@link Player#hasPermission(String)} so Bukkit OP and plugin.yml
     * default permission semantics stay intact while still hitting LuckPerms' native LPPermissible cache.
     */
    @Override
    public boolean hasPermission(Player player, String permission) {
        return player.hasPermission(permission);
    }

    /**
     * Captures a single {@link CachedPermissionData} snapshot once per batch so checking hundreds
     * of catalog permissions (e.g. pets, cosmetics, titles) avoids repeating PlayerAdapter and
     * QueryOptions resolution on every node while still respecting Bukkit defaults on UNDEFINED.
     */
    @Override
    public Predicate<String> batchChecker(Player player) {
        CachedPermissionData permData = playerAdapter.getPermissionData(player);
        return perm -> {
            Tristate state = permData.checkPermission(perm);
            return state != Tristate.UNDEFINED ? state.asBoolean() : player.hasPermission(perm);
        };
    }

    @Override
    public CompletableFuture<Boolean> hasPermissionAsync(UUID playerId, String permission) {
        return loadOrGetUser(playerId).thenApply(user -> {
            QueryOptions opts = api.getContextManager().getQueryOptions(user)
                    .orElseGet(QueryOptions::defaultContextualOptions);
            return user.getCachedData().getPermissionData(opts).checkPermission(permission).asBoolean();
        });
    }

    @Override
    public UserMeta userMeta(Player player) {
        User user = playerAdapter.getUser(player);
        QueryOptions opts = playerAdapter.getQueryOptions(player);
        return extractMeta(user, opts);
    }

    @Override
    public CompletableFuture<UserMeta> userMetaAsync(UUID playerId) {
        return loadOrGetUser(playerId).thenApply(user -> {
            QueryOptions opts = api.getContextManager().getQueryOptions(user)
                    .orElseGet(QueryOptions::defaultContextualOptions);
            return extractMeta(user, opts);
        });
    }

    @Override
    public Map<String, Boolean> effectivePermissions(Player player) {
        return playerAdapter.getPermissionData(player).getPermissionMap();
    }

    @Override
    public void close() {
        subscription.close();
    }

    private CompletableFuture<User> loadOrGetUser(UUID playerId) {
        User loaded = api.getUserManager().getUser(playerId);
        return loaded != null ? CompletableFuture.completedFuture(loaded) : api.getUserManager().loadUser(playerId);
    }

    private static UserMeta extractMeta(User user, QueryOptions opts) {
        CachedMetaData data = user.getCachedData().getMetaData(opts);
        Collection<Group> inherited = user.getInheritedGroups(opts);
        Set<String> groups = new HashSet<>(inherited.size() + 1);
        String primary = user.getPrimaryGroup();
        groups.add(primary);
        for (Group g : inherited) groups.add(g.getName());
        Map<String, List<String>> rawMeta = data.getMeta();
        Map<String, String> flatMeta = new HashMap<>(rawMeta.size());
        for (var entry : rawMeta.entrySet()) {
            List<String> values = entry.getValue();
            if (values != null && !values.isEmpty()) flatMeta.put(entry.getKey(), values.getFirst());
        }
        return new UserMeta(primary, groups, data.getPrefix(), data.getSuffix(), data.getWeight(), flatMeta);
    }
}
