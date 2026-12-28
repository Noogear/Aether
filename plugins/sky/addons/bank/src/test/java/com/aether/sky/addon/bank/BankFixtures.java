package com.aether.sky.addon.bank;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.kernel.ResourceScope;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;

final class BankFixtures {
    private BankFixtures() {}

    static SharedDatabaseRegistry.Handle handle(DatabasePool pool) {
        return new SharedDatabaseRegistry.Handle() {
            @Override public DatabasePool pool() { return pool; }
            @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { throw new AssertionError("Financial state must not be part of an island archive"); }
            @Override public String table(String logicalName) { return logicalName; }
        };
    }

    static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
