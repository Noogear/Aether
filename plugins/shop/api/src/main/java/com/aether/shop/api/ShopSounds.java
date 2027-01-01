package com.aether.shop.api;

import org.bukkit.entity.Player;

/** 商店各扩展共用的界面音效。异步结算只在结果确定后通知原玩家。 */
@FunctionalInterface
public interface ShopSounds {
    /** 打开列表、核对信息、改变选择、操作完成、需要留意。 */
    enum Cue { OPEN, REVIEW, SELECT, SUCCESS, NOTICE }

    /** 可从异步回调调用，声音只对本次会话的玩家播放。 */
    void play(Player viewer, Cue cue);
}
