package com.aether.engine.world;

/** Tests sparse block entity coordinates relative to the template minimum. */
@FunctionalInterface
public interface BlockFilter {
    boolean matches(int x, int y, int z);
}
