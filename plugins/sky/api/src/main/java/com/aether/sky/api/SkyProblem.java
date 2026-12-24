package com.aether.sky.api;

/** Expected rejection whose message is rendered for the recipient at the UI boundary. */
public final class SkyProblem extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final transient Object[] values;

    public SkyProblem(String key, Object... values) {
        super(key);
        this.values = values.clone();
    }

    public String describe(SkyService sky, org.bukkit.entity.Player player) {
        return sky.text(player, getMessage(), values);
    }
}
