package com.aether.core.contract;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Thread-ownership contract annotations checked by architecture guards and reviews. */
public final class ThreadContracts {

    private ThreadContracts() {}

    /** Marks a type or method restricted to the server or region tick thread. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface TickThreadOnly {}

    /** Marks a type or method restricted to the owning Folia region thread. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface RegionThreadOnly {}

    /** Marks a type or method that must only run off the main or region tick thread. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface AsyncOnly {}

    /** Marks a type or method safe to invoke on Netty I/O event-loop threads. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface NettyThreadSafe {}

    /** Marks a type or method safe for concurrent invocation across threads. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface ThreadSafe {}
}
