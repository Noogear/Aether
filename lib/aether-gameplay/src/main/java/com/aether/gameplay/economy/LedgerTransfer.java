package com.aether.gameplay.economy;

import org.jspecify.annotations.Nullable;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable atomic multi-leg transfer specification executed by {@link EconomyLedgerService}.
 */
public record LedgerTransfer(
        UUID txId,
        TxChannel channel,
        String sourcePlugin,
        @Nullable UUID actorId,
        List<Leg> legs,
        String note
) {
    /** Single balance delta leg within an atomic multi-leg {@link LedgerTransfer}. */
    public record Leg(
            AccountId account,
            CurrencyId currency,
            long deltaMinor,
            boolean requireNonNegative,
            long maxBalanceMinor
    ) {
        public Leg {
            Objects.requireNonNull(account, "account");
            Objects.requireNonNull(currency, "currency");
            if (maxBalanceMinor <= 0L) {
                throw new IllegalArgumentException("maxBalanceMinor must be positive: " + maxBalanceMinor);
            }
        }
    }

    public LedgerTransfer {
        Objects.requireNonNull(txId, "txId");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(sourcePlugin, "sourcePlugin");
        Objects.requireNonNull(legs, "legs");
        Objects.requireNonNull(note, "note");
        if (legs.isEmpty()) {
            throw new IllegalArgumentException("LedgerTransfer must contain at least one leg");
        }
        legs = List.copyOf(legs);
    }

    /** 与持久回执使用同一口径，允许同一账户在一笔交易中多次出现。 */
    public java.util.Map<TransferResult.BalanceKey, Long> deltas() {
        var result = new Object2LongOpenHashMap<TransferResult.BalanceKey>();
        for (var leg : legs) {
            var key = new TransferResult.BalanceKey(leg.account(), leg.currency());
            result.put(key, Math.addExact(result.getLong(key), leg.deltaMinor()));
        }
        return java.util.Map.copyOf(result);
    }

    public static LedgerTransfer mint(
            UUID txId,
            TxChannel channel,
            String sourcePlugin,
            @Nullable UUID actorId,
            AccountId receiver,
            CurrencySpec currency,
            long amountMinor,
            String note
    ) {
        if (amountMinor <= 0L) {
            throw new IllegalArgumentException("Mint amount must be positive: " + amountMinor);
        }
        long maxBalance = currency.rules().maxBalanceMinor();
        return new LedgerTransfer(
                txId, channel, sourcePlugin, actorId,
                List.of(
                        new Leg(AccountId.SYSTEM_FAUCET, currency.id(), -amountMinor, false, Long.MAX_VALUE),
                        new Leg(receiver, currency.id(), amountMinor, false, maxBalance)
                ),
                note
        );
    }

    public static LedgerTransfer burn(
            UUID txId,
            TxChannel channel,
            String sourcePlugin,
            @Nullable UUID actorId,
            AccountId payer,
            CurrencySpec currency,
            long amountMinor,
            String note
    ) {
        if (amountMinor <= 0L) {
            throw new IllegalArgumentException("Burn amount must be positive: " + amountMinor);
        }
        long maxBalance = currency.rules().maxBalanceMinor();
        return new LedgerTransfer(
                txId, channel, sourcePlugin, actorId,
                List.of(
                        new Leg(payer, currency.id(), -amountMinor, true, maxBalance),
                        new Leg(AccountId.SYSTEM_SINK, currency.id(), amountMinor, false, Long.MAX_VALUE)
                ),
                note
        );
    }

    public static LedgerTransfer pay(
            UUID txId,
            String sourcePlugin,
            UUID senderId,
            UUID receiverId,
            CurrencySpec currency,
            long grossAmountMinor,
            long taxMinor,
            String note
    ) {
        if (grossAmountMinor <= 0L || taxMinor < 0L || taxMinor >= grossAmountMinor) {
            throw new IllegalArgumentException("Invalid transfer amounts: gross=" + grossAmountMinor + ", tax=" + taxMinor);
        }
        long netMinor = grossAmountMinor - taxMinor;
        long maxBalance = currency.rules().maxBalanceMinor();
        List<Leg> legs = taxMinor > 0L
                ? List.of(
                        new Leg(AccountId.player(senderId), currency.id(), -grossAmountMinor, true, maxBalance),
                        new Leg(AccountId.player(receiverId), currency.id(), netMinor, false, maxBalance),
                        new Leg(AccountId.SYSTEM_TAX, currency.id(), taxMinor, false, Long.MAX_VALUE)
                )
                : List.of(
                        new Leg(AccountId.player(senderId), currency.id(), -grossAmountMinor, true, maxBalance),
                        new Leg(AccountId.player(receiverId), currency.id(), netMinor, false, maxBalance)
                );
        return new LedgerTransfer(txId, TxChannel.PAY, sourcePlugin, senderId, legs, note);
    }
}
