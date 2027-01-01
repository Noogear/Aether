package com.aether.shop.api;

import org.bukkit.GameMode;
import org.bukkit.entity.Player;

/** 商店体系共用的权限键、调价边界与游戏模式准入规则（单一权威定义）。 */
public final class ShopAccess {
    public static final String USE = "aethershop.use";
    public static final String ADMIN = "aethershop.admin";
    public static final String BYPASS_GAMEMODE = "aethershop.bypass.gamemode";
    public static final int MIN_FACTOR_BPS = 100;
    public static final int MAX_FACTOR_BPS = 100_000;

    private ShopAccess() {}

    /** 生存/冒险模式始终允许；创造模式仅在拥有豁免权限或开启管理员创造放行且具备管理权限时允许。 */
    public static boolean canTrade(GameMode mode, boolean bypassPerm, boolean adminPerm, boolean allowAdminCreative) {
        if (mode == GameMode.SURVIVAL || mode == GameMode.ADVENTURE) return true;
        return mode == GameMode.CREATIVE && (bypassPerm || (allowAdminCreative && adminPerm));
    }

    /** 校验在线玩家的基础使用权限与当前游戏模式准入资格。 */
    public static boolean canTrade(Player player, boolean allowAdminCreative) {
        return player.isOnline() && player.hasPermission(USE)
                && canTrade(player.getGameMode(), player.hasPermission(BYPASS_GAMEMODE),
                player.hasPermission(ADMIN), allowAdminCreative);
    }
}
