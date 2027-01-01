package com.aether.shop.api;

import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.core.ViewCatalog;
import org.jspecify.annotations.Nullable;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.dialog.DialogView;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

/** 官方市场和箱子店共用的商品预览、整批选择与物品说明。 */
public final class ShopViewItems {
    private ShopViewItems() {}

    /** 只有当前页的记录需要在玩家所属线程生成展示物品。 */
    public static <T> ViewDataSource.PageResult page(com.aether.core.db.DatabasePool.Page<T> page,
                                                     java.util.function.Function<T, Entry> icon) {
        return new ViewDataSource.PageResult(page.rows().stream().map(icon).toList(), page.total(), page.total());
    }

    /** 首次打开清空上次错误。重绘读取当前表单的错误，保留玩家已经填好的内容。 */
    public static DialogView form(ViewCatalog.OpenRequest request, AetherSession session, SessionKey<Component> problem) {
        session.remove(problem);
        return DialogView.from(request.withParams(new TextParams() {
            @Override public @Nullable String string(String key) { return null; }
            @Override public @Nullable Component component(String key) {
                if (!key.equals("form.problem")) return null;
                var error = session.get(problem);
                return error == null ? Component.empty() : error;
            }
        }));
    }

    /** 只向对话框传递展示副本。报价和交付仍以交易凭据为准。 */
    public static void preview(DialogView view, ItemStack sample) {
        var items = List.of(Entry.of(sample, Map.of()));
        view.source("shop:sample", ViewDataSource.sync(_ -> items));
    }

    /** 连续等差批次使用滑杆，多个配方给出不等距批次时只列出可选数量。 */
    public static void amounts(DialogView view, BitSet choices, int selected) {
        int first = choices.nextSetBit(1);
        int end = choices.length() - 1;
        int next = choices.nextSetBit(first + 1);
        if (first < 1 || next < 0 || choices.get(0)) throw new IllegalArgumentException("Expected multiple positive amounts");
        int step = next - first;
        int initial = choices.previousSetBit(Math.min(end, selected));
        String value = Integer.toString(initial < 1 ? first : initial);
        boolean slider = regular(choices, first, step);
        view.arg("minimum", Integer.toString(first)).arg("maximum", Integer.toString(end))
                .arg("step", Integer.toString(step)).arg("quantity", value).arg("slider", Boolean.toString(slider))
                .var("initial.quantity", value)
                .source("shop:amounts", ViewDataSource.sync(_ -> slider ? List.of() : choices.stream()
                        .mapToObj(count -> Entry.of(null, Map.of("id", Integer.toString(count)))).toList()));
    }

    static boolean regular(BitSet choices, int first, int step) {
        for (int n = first; n >= 0; ) {
            int next = choices.nextSetBit(n + 1);
            if (next > 0 && next - n != step) return false;
            n = next;
        }
        return true;
    }

    /** 每个合法件数对应一个置位。按钮只改变当前视图的选择。 */
    public static void picker(ContainerView view, ItemStack sample, BitSet allowed) {
        if (allowed.isEmpty() || allowed.get(0) || allowed.length() - 1 > sample.getMaxStackSize()) {
            throw new IllegalArgumentException("Invalid stack quantities: " + allowed);
        }
        var choices = (BitSet) allowed.clone();
        view.var("quantity", Integer.toString(choices.nextSetBit(1)))
                .source("shop:sample", ViewDataSource.sync(ctx ->
                        List.of(Entry.of(sample.asQuantity(amount(ctx)), Map.of()))))
                .source("shop:steps", ViewDataSource.sync(ctx -> steps(choices, amount(ctx))));
    }

    /** 本次渲染选择的件数，供商品和买卖按钮共同使用。 */
    public static int amount(ViewDataSource.Context ctx) {
        return Integer.parseInt(ctx.vars().get("quantity"));
    }

    // 短按走到相邻的合法数量。快速调整也按整批跳转，重合的按钮不重复展示。
    static List<Entry> steps(BitSet allowed, int count) {
        if (!allowed.get(count)) throw new IllegalArgumentException("Invalid selection: " + count);
        int min = allowed.nextSetBit(1);
        int max = allowed.length() - 1;
        int less = allowed.previousSetBit(count - 1);
        int more = allowed.nextSetBit(count + 1);
        int down = allowed.previousSetBit(Math.max(min, count - 10));
        int up = allowed.nextSetBit(Math.min(max, count + 10));
        return List.of(target(count, min == less ? count : min),
                target(count, down == min || down == less ? count : down), target(count, less),
                target(count, more), target(count, up == max || up == more ? count : up),
                target(count, max == more ? count : max));
    }

    private static Entry target(int count, int value) {
        if (value < 0 || value == count) return Entry.of(null, Map.of("qty.enabled", "false"));
        return Entry.of(null, Map.of("qty.enabled", "true", "qty.target", Integer.toString(value),
                "qty.delta", Integer.toString(Math.abs(value - count))));
    }

    /** 保留预览副本原有的名称和说明，按查看者语言追加提示。 */
    public static void appendLore(Player viewer, ItemStack icon, List<Component> hints) {
        var lore = icon.getData(DataComponentTypes.LORE);
        var lines = new ArrayList<Component>();
        if (lore != null && !lore.lines().isEmpty()) {
            lines.addAll(lore.lines().subList(0, Math.min(lore.lines().size(), 255 - hints.size())));
            lines.add(Component.empty());
        }
        for (var hint : hints) lines.add(MessageBundle.localized(viewer, hint)
                .decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE));
        icon.setData(DataComponentTypes.LORE, ItemLore.lore(lines));
    }
}
