/**
 * Use SessionCooldown for state that expires on detach. Bind cross-login timers and charges
 * once per component from the host's CooldownStore using stable, namespaced IDs.
 * A full store rejects new owners. Each reservation includes one minute of slack for renewals.
 * The host releases the in-memory store on shutdown.
 */
@org.jspecify.annotations.NullMarked
package com.aether.gameplay.cooldown;
