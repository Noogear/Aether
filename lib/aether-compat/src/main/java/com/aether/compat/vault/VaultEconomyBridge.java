package com.aether.compat.vault;

import com.aether.engine.text.MessageBundle;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import net.milkbowl.vault.economy.AbstractEconomy;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Vault {@link Economy} soft bridge delegating directly to {@link EconomyLedgerService}'s
 * primary currency without blocking offline name lookups.
 */
@SuppressWarnings("deprecation")
final class VaultEconomyBridge extends AbstractEconomy {

    private static final EconomyResponse NO_BANKS = new EconomyResponse(
            0.0D, 0.0D, EconomyResponse.ResponseType.NOT_IMPLEMENTED,
            "Bank accounts are not supported by this Vault economy bridge"
    );

    private final Plugin owner;
    private final EconomyLedgerService ledger;

    private VaultEconomyBridge(Plugin owner, EconomyLedgerService ledger) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    static ResourceScope.Registration attach(Plugin owner, EconomyLedgerService ledger) {
        VaultEconomyBridge bridge = new VaultEconomyBridge(owner, ledger);
        Bukkit.getServicesManager().register(Economy.class, bridge, owner, ServicePriority.Highest);
        return () -> Bukkit.getServicesManager().unregister(Economy.class, bridge);
    }

    @Override public boolean isEnabled() { return owner.isEnabled(); }
    @Override public String getName() { return "AetherEconomy"; }
    @Override public boolean hasBankSupport() { return false; }
    @Override public int fractionalDigits() { return primary().scale(); }

    @Override
    public String format(double amount) {
        if (!Double.isFinite(amount)) return primary().symbol() + amount;
        try {
            return primary().format(toMinor(amount));
        } catch (ArithmeticException overflow) {
            return primary().symbol() + amount;
        }
    }

    @Override public String currencyNamePlural() { return MessageBundle.plain(null, primary().displayName()); }
    @Override public String currencyNameSingular() { return currencyNamePlural(); }

    @Override public boolean hasAccount(@Nullable OfflinePlayer player) { return player != null; }
    @Override public boolean hasAccount(@Nullable OfflinePlayer player, @Nullable String worldName) { return hasAccount(player); }
    @Override public boolean hasAccount(@Nullable String playerName) { return resolveUuid(playerName) != null; }
    @Override public boolean hasAccount(@Nullable String playerName, @Nullable String worldName) { return hasAccount(playerName); }

    @Override public boolean createPlayerAccount(@Nullable OfflinePlayer player) { return player != null; }
    @Override public boolean createPlayerAccount(@Nullable OfflinePlayer player, @Nullable String worldName) { return createPlayerAccount(player); }
    @Override public boolean createPlayerAccount(@Nullable String playerName) { return resolveUuid(playerName) != null; }
    @Override public boolean createPlayerAccount(@Nullable String playerName, @Nullable String worldName) { return createPlayerAccount(playerName); }

    @Override
    public double getBalance(@Nullable OfflinePlayer player) {
        return player == null ? 0.0D : balanceOf(player.getUniqueId());
    }

    @Override public double getBalance(@Nullable OfflinePlayer player, @Nullable String world) { return getBalance(player); }

    @Override
    public double getBalance(@Nullable String playerName) {
        UUID id = resolveUuid(playerName);
        if (id == null) throw new IllegalStateException("Account unknown or loading");
        return balanceOf(id);
    }

    @Override public double getBalance(@Nullable String playerName, @Nullable String world) { return getBalance(playerName); }

    @Override public boolean has(@Nullable OfflinePlayer player, double amount) { return player != null && hasAmount(player.getUniqueId(), amount); }
    @Override public boolean has(@Nullable OfflinePlayer player, @Nullable String world, double amount) { return has(player, amount); }

    @Override
    public boolean has(@Nullable String playerName, double amount) {
        UUID id = resolveUuid(playerName);
        return id != null && hasAmount(id, amount);
    }

    @Override public boolean has(@Nullable String playerName, @Nullable String world, double amount) { return has(playerName, amount); }

    @Override public EconomyResponse withdrawPlayer(@Nullable OfflinePlayer player, double amount) { return player == null ? fail("Null player") : mutate(player.getUniqueId(), amount, false); }
    @Override public EconomyResponse withdrawPlayer(@Nullable OfflinePlayer player, @Nullable String world, double amount) { return withdrawPlayer(player, amount); }

    @Override
    public EconomyResponse withdrawPlayer(@Nullable String playerName, double amount) {
        UUID id = resolveUuid(playerName);
        return id == null ? fail("Player unknown or loading, retry") : mutate(id, amount, false);
    }

    @Override public EconomyResponse withdrawPlayer(@Nullable String playerName, @Nullable String world, double amount) { return withdrawPlayer(playerName, amount); }

    @Override public EconomyResponse depositPlayer(@Nullable OfflinePlayer player, double amount) { return player == null ? fail("Null player") : mutate(player.getUniqueId(), amount, true); }
    @Override public EconomyResponse depositPlayer(@Nullable OfflinePlayer player, @Nullable String world, double amount) { return depositPlayer(player, amount); }

    @Override
    public EconomyResponse depositPlayer(@Nullable String playerName, double amount) {
        UUID id = resolveUuid(playerName);
        return id == null ? fail("Player unknown or loading, retry") : mutate(id, amount, true);
    }

    @Override public EconomyResponse depositPlayer(@Nullable String playerName, @Nullable String world, double amount) { return depositPlayer(playerName, amount); }

    @Override public EconomyResponse createBank(String name, String player) { return NO_BANKS; }
    @Override public EconomyResponse deleteBank(String name) { return NO_BANKS; }
    @Override public EconomyResponse bankBalance(String name) { return NO_BANKS; }
    @Override public EconomyResponse bankHas(String name, double amount) { return NO_BANKS; }
    @Override public EconomyResponse bankWithdraw(String name, double amount) { return NO_BANKS; }
    @Override public EconomyResponse bankDeposit(String name, double amount) { return NO_BANKS; }
    @Override public EconomyResponse isBankOwner(String name, String playerName) { return NO_BANKS; }
    @Override public EconomyResponse isBankMember(String name, String playerName) { return NO_BANKS; }
    @Override public List<String> getBanks() { return List.of(); }

    private CurrencySpec primary() {
        return ledger.currencies().primaryVault();
    }

    private long toMinor(double amount) {
        return MoneyMath128.fromDouble(amount, primary().scale(), MoneyMath128.Rounding.HALF_UP);
    }

    private double balanceOf(UUID playerId) {
        CurrencySpec spec = primary();
        Long value = ledger.balanceIfReady(AccountId.player(playerId), spec.id());
        if (value == null) throw new IllegalStateException("Account loading, retry balance query");
        return spec.toMajorDouble(value);
    }

    private boolean hasAmount(UUID playerId, double amount) {
        if (!Double.isFinite(amount) || amount < 0.0D) return false;
        CurrencySpec spec = primary();
        try {
            Long value = ledger.balanceIfReady(AccountId.player(playerId), spec.id());
            return value != null && value >= toMinor(amount);
        } catch (ArithmeticException overflow) {
            return false;
        }
    }

    private @Nullable UUID resolveUuid(@Nullable String playerName) {
        if (playerName == null || playerName.isBlank()) return null;
        Player online = Bukkit.getPlayerExact(playerName);
        if (online != null) return online.getUniqueId();
        return ledger.playerIfReady(playerName);
    }

    private EconomyResponse mutate(UUID playerId, double amount, boolean deposit) {
        if (!Double.isFinite(amount) || amount < 0.0D) {
            return fail("Amount must be finite and non-negative");
        }
        CurrencySpec spec = primary();
        long minor;
        try {
            minor = MoneyMath128.fromDouble(amount, spec.scale(), MoneyMath128.Rounding.HALF_UP);
        } catch (ArithmeticException overflow) {
            return fail("Amount exceeds supported range");
        }
        Long current = ledger.balanceIfReady(AccountId.player(playerId), spec.id());
        if (current == null) return fail("Account loading, retry");
        if (minor == 0L) {
            return new EconomyResponse(0.0D, spec.toMajorDouble(current), EconomyResponse.ResponseType.SUCCESS, "");
        }
        AccountId account = AccountId.player(playerId);
        return switch (ledger.tryNewTransfer(id -> deposit
                ? LedgerTransfer.mint(id, TxChannel.VAULT, "Vault", playerId, account, spec, minor, "vault-deposit")
                : LedgerTransfer.burn(id, TxChannel.VAULT, "Vault", playerId, account, spec, minor, "vault-withdraw"))) {
            case TransferResult.Committed ok -> {
                long after = Objects.requireNonNull(ok.postBalances().get(new TransferResult.BalanceKey(account, spec.id())),
                        () -> "Committed transfer " + ok.txId() + " missing post-balance for " + account);
                yield new EconomyResponse(spec.toMajorDouble(minor), spec.toMajorDouble(after), EconomyResponse.ResponseType.SUCCESS, "");
            }
            case TransferResult.Rejected rej -> new EconomyResponse(
                    0.0D, spec.toMajorDouble(current), EconomyResponse.ResponseType.FAILURE, rej.detail()
            );
        };
    }

    private static EconomyResponse fail(String reason) {
        return new EconomyResponse(0.0D, 0.0D, EconomyResponse.ResponseType.FAILURE, reason);
    }
}
