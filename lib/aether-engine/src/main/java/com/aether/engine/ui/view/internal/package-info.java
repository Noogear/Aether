/**
 * Engine-internal runtime, state store, action parser/executor, and YAML parse helpers shared
 * exclusively by sibling declarative view packages ({@code ui.view.container}, {@code ui.view.dialog}).
 * Blocked from external modules and plugins by {@code BytecodeArchGuard} and {@code aether-guard}.
 */
@org.jspecify.annotations.NullMarked
package com.aether.engine.ui.view.internal;
