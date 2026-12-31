package com.aether.sky.app.ui;

import com.aether.sky.api.SkyProblem;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Island administrator grammar shared by registration, token validation and completion. */
enum AdminBranch {
    PURGE(Verb.PROTECT), CREATE, SNAPSHOT(Verb.CREATE, Verb.LIST, Verb.RESTORE, Verb.DELETE),
    DELETE(Verb.HARD), RESET, EVACUATE, RESETHOMES,
    LOCK, OPEN, SETNAME, SETDESC, SETMAXSIZE,
    SETOWNER, ADDMEMBER, KICK, BAN, UNBAN,
    HOME(Verb.LIST, Verb.SET, Verb.DELETE), SPAWN,
    ROLE(Verb.LIST, Verb.CREATE, Verb.DELETE, Verb.ASSIGN, Verb.SET),
    COOP(Verb.LIST, Verb.ADD, Verb.REMOVE),
    META(Verb.LIST, Verb.GET, Verb.SET, Verb.REMOVE),
    SETTING, GUEST(Verb.SET), MEMBER(Verb.SET);

    enum Verb {
        PROTECT, CREATE, LIST, RESTORE, DELETE, HARD, SET, ASSIGN, ADD, REMOVE, GET;
        final String id = name().toLowerCase(Locale.ROOT);
    }

    static final List<AdminBranch> ROSTER = List.of(SETOWNER, ADDMEMBER, KICK, BAN, UNBAN);
    final String id = name().toLowerCase(Locale.ROOT);
    final List<String> actions;
    private final Verb[] verbs;

    AdminBranch(Verb... verbs) {
        this.verbs = verbs;
        actions = Arrays.stream(verbs).map(v -> v.id).toList();
    }

    Verb require(String token) {
        for (Verb verb : verbs) if (verb.id.equals(token)) return verb;
        throw new SkyProblem("errors.invalid");
    }

    boolean playerArgument(String[] args) {
        if (args.length == 1) return this != PURGE && this != SNAPSHOT;
        if (args.length == 2) return ROSTER.contains(this) || this == SNAPSHOT
                || this == PURGE && Verb.PROTECT.id.equals(args[0]);
        if (args.length != 3) return false;
        return switch (this) {
            case ROLE -> Verb.ASSIGN.id.equals(args[1]);
            case COOP -> Verb.ADD.id.equals(args[1]) || Verb.REMOVE.id.equals(args[1]);
            case MEMBER -> Verb.SET.id.equals(args[1]);
            default -> false;
        };
    }
}
