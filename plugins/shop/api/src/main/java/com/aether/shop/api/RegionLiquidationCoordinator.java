package com.aether.shop.api;

import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/** 物理商店的区域清算协作接口，不依赖特定的领地插件。 */
public interface RegionLiquidationCoordinator {
    /** 转让保留有权店铺，撤销删除只需过滤旧库存。 */
    enum Kind { KEEP, TRANSFER, LIQUIDATE }

    /** 与区域持久变更共用的操作号。 */
    record Change(UUID operation, UUID island, Kind kind, UUID owner, @Nullable UUID successor, Predicate<UUID> trusted) {
        public Change {
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(island, "island");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(trusted, "trusted");
            if (kind == Kind.TRANSFER && successor == null) throw new IllegalArgumentException("Missing transfer successor");
        }

        public @Nullable UUID nextOwner(UUID current) {
            return switch (kind) {
                case KEEP -> current;
                case LIQUIDATE -> null;
                case TRANSFER -> current.equals(owner) ? successor : trusted.test(current) ? current : null;
            };
        }
    }

    boolean available();
    CompletableFuture<Void> initialized();

    /** 仅在裁决已提交后，重新核对受影响店铺的入货权限。 */
    CompletableFuture<Void> resume(UUID box);
    CompletableFuture<Void> stage(Change change);
    CompletableFuture<Void> commit(UUID operation);
    CompletableFuture<Void> abort(UUID operation);
}
