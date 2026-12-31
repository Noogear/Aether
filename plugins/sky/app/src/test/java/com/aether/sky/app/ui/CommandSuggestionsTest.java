package com.aether.sky.app.ui;

import com.aether.core.registry.AetherRegistry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.PermissionFixture;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.*;

final class CommandSuggestionsTest {
    @Test void helpUsesPublicCountsAndKeepsTheWholeGreedyPrefix() {
        var categories = List.of("team", "addons");
        ToIntFunction<String> count = group -> switch (group) {
            case "team" -> 9;
            case "addons" -> 0;
            default -> 24;
        };
        assertEquals(List.of("team", "addons", "1", "2", "3"), CommandSuggestions.help("", categories, 8, count));
        assertEquals(List.of("team  1", "team  2"), CommandSuggestions.help("team  2", categories, 8, count));
        assertEquals(List.of("addons 1"), CommandSuggestions.help("addons ", categories, 8, count));
        assertTrue(CommandSuggestions.help("other ", categories, 8, count).isEmpty());
        assertTrue(CommandSuggestions.help("team 2 ", categories, 8, count).isEmpty());
    }

    @Test void adminSuggestionsFollowTheActiveRegistrationIncludingOutOfOrderClose() {
        var registry = AetherRegistry.<SkyCommandRouter.Branch<CommandSender>>create("sky_admin_test");
        var first = new SkyCommandRouter.Branch<CommandSender>(SkyCommandRouter.Group.ADDONS,
                SkyCommandRouter.Access.BEFORE_READY, (_, _) -> {}, (_, input) -> List.of(input + "a"));
        var second = new SkyCommandRouter.Branch<CommandSender>(SkyCommandRouter.Group.ADDONS,
                SkyCommandRouter.Access.NORMAL, (_, _) -> {}, (_, input) -> List.of(input + "b"));
        try (var initial = registry.register("biomes", first)) {
            try (var active = registry.register("biomes", second)) {
                assertFalse(registry.require("biomes").available(false));
                assertEquals(List.of("set b"), registry.require("biomes").suggestions().apply(null, "set "));
            }
            assertTrue(registry.require("biomes").available(false));
            assertEquals(List.of("set a"), registry.require("biomes").suggestions().apply(null, "set "));
            try (var active = registry.register("biomes", second)) {
                initial.close();
                assertSame(second, registry.require("biomes"));
            }
        }
        assertNull(registry.find("biomes"));
    }

    @Test void teamActionsValidateTheirShapeBeforeResolvingAnyPlayer() {
        assertArrayEquals(new String[]{"user", "member"}, TeamCommands.targetArgs("assign", "user  member"));
        assertArrayEquals(new String[]{"user", "+30m"}, TeamCommands.targetArgs("coop", "user +30m"));
        assertEquals(4, TeamCommands.targetArgs("coop", "user 0 false coop").length);
        assertThrows(SkyProblem.class, () -> TeamCommands.targetArgs("coop", "policy owner"));
        assertThrows(SkyProblem.class, () -> TeamCommands.targetArgs("coop", "user +30m false"));
        for (String action : List.of("ban", "kick", "unban", "transfer", "expel", "uncoop")) {
            assertThrows(SkyProblem.class, () -> TeamCommands.targetArgs(action, "user extra"));
        }
    }

    private static IslandData island() {
        var view = new Island(UUID.randomUUID(), UUID.randomUUID(), "island",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        return new IslandData(view, IslandStatus.ACTIVE, 0, "test", 0);
    }

    @Test void completionHonorsExposurePriorityAndOptionalWorldArguments(@TempDir Path db) {
        var flags = PermissionFixture.loaded(db);
        var data = island();
        var worlds = flags.requireLive().dimensions();
        flags.initialize(data, worlds);
        var actor = UUID.randomUUID();
        data.members().put(actor, new IslandData.Member("manager", TriStateBitSet.EMPTY));
        var policy = flags.policy(0);
        for (var branch : AdminBranch.values()) {
            for (var word : branch.actions) assertEquals(word, branch.require(word).id);
            assertThrows(SkyProblem.class, () -> branch.require("unknown"));
        }
        assertTrue(AdminBranch.ADDMEMBER.playerArgument(new String[]{"alex", ""}));
        assertFalse(AdminBranch.ROLE.playerArgument(new String[]{"alex", "delete", ""}));
        assertTrue(AdminBranch.ROLE.playerArgument(new String[]{"alex", "assign", ""}));
        assertEquals(List.of("alex  set"), CommandSuggestions.prefixed("alex  s",
                CommandSuggestions.adminValues(AdminBranch.GUEST, new String[]{"alex", "s"}, policy, worlds)));
        assertEquals(List.of("inherit", "allow", "deny"), CommandSuggestions.adminValues(AdminBranch.MEMBER,
                new String[]{"alex", "set", "bob", "build", ""}, policy, worlds));
        assertEquals(worlds, CommandSuggestions.adminValues(AdminBranch.ROLE,
                new String[]{"alex", "set", "builder", "build", "allow", ""}, policy, worlds));
        var visitor = CommandSuggestions.values("flag", new String[]{"visitor", ""}, actor, data, policy, worlds);
        var available = policy.visible(TargetScope.VISITOR).flags().stream()
                .filter(f -> policy.editable(TargetScope.VISITOR, f)).map(f -> f.key()).toList();
        assertEquals(available, visitor);
        assertFalse(visitor.contains("permissions"));
        assertTrue(CommandSuggestions.values("flag", new String[]{"manager", ""}, actor, data, policy, worlds).isEmpty());
        var roles = CommandSuggestions.values("coop", new String[]{"user", "0", "false", ""}, actor, data, policy, worlds);
        assertTrue(roles.contains("coop"));
        assertFalse(roles.contains("manager"));
        assertFalse(CommandSuggestions.values("deltemplate", new String[]{""}, actor, data, policy, worlds).contains("member"));
        assertTrue(CommandSuggestions.values("expert", new String[]{""}, actor, data, policy, worlds).contains("manager"));
        var sources = CommandSuggestions.values("copyworld", new String[]{""}, actor, data, policy, worlds);
        assertFalse(sources.contains("manager"));
        assertTrue(sources.contains("builder"));
        var context = new PermissionCommands.EditContext(data, worlds.getFirst(), "main", flags.requireLive());
        var parts = new String[]{"visitor", "interact", "allow", worlds.getLast()};
        assertEquals(worlds, CommandSuggestions.values("flag", parts, actor, data, policy, worlds));
        assertEquals(worlds.getLast(), PermissionCommands.world(context, parts, 3));
        assertEquals(worlds.getFirst(), PermissionCommands.world(context, new String[]{"visitor"}, 1));
        assertThrows(SkyProblem.class, () -> PermissionCommands.world(context, new String[]{"rule", "missing"}, 1));
    }

    @Test void deletingATemplateCannotPromoteAffectedMembersAboveTheEditor(@TempDir Path db) {
        var flags = PermissionFixture.loaded(db);
        var data = island();
        flags.initialize(data, flags.requireLive().dimensions());
        var editor = UUID.randomUUID();
        var target = UUID.randomUUID();
        data.members().put(editor, new IslandData.Member("admin", TriStateBitSet.EMPTY));
        data.members().put(target, new IslandData.Member("builder", TriStateBitSet.EMPTY));
        var base = data.requireTemplate("member");
        data.putTemplate("member", new PermissionTemplate("member", 999, base.bits(), base.worlds()));
        assertThrows(SkyProblem.class, () -> PermissionCommands.removeTemplate(data, editor, "builder"));
        assertEquals("builder", data.template(target));
        PermissionCommands.removeTemplate(data, data.owner(), "builder");
        assertEquals("member", data.template(target));
    }
}
