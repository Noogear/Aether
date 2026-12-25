package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Core pre-compiled action AST. Cross-plugin behaviors are dispatched via command actions
 * ({@link PlayerCmd} and {@link ConsoleCmd}); {@link UiAction} is reserved for internal engine
 * view controls.
 */
@ThreadSafe
public sealed interface ActionNode permits
        ActionNode.Sequence,
        ActionNode.Branch,
        ActionNode.Switch,
        ActionNode.Delay,
        ActionNode.Return,
        ActionNode.SetVar,
        ActionNode.ToggleVar,
        ActionNode.IncVar,
        ActionNode.PlayerCmd,
        ActionNode.ConsoleCmd,
        ActionNode.Message,
        ActionNode.ActionBar,
        ActionNode.Title,
        ActionNode.Sound,
        ActionNode.UiAction {

    int DEFAULT_TITLE_FADE_IN = 10;
    int DEFAULT_TITLE_STAY = 40;
    int DEFAULT_TITLE_FADE_OUT = 10;
    int MAX_TITLE_FADE = 200;
    int MAX_TITLE_STAY = 600;
    float MAX_SOUND_VOLUME = 100.0F;
    float MAX_SOUND_PITCH = 2.0F;

    record Sequence(List<ActionNode> nodes) implements ActionNode {
        public Sequence {
            nodes = List.copyOf(Objects.requireNonNull(nodes, "nodes"));
        }
    }

    record Branch(ConditionExpr condition, ActionProgram actions, ActionProgram deny) implements ActionNode {
        public Branch {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(actions, "actions");
            Objects.requireNonNull(deny, "deny");
        }
    }

    /** Multi-way {@code when}/{@code switch} dispatch evaluating {@code source} once with O(1) lookup. */
    record Switch(CompiledText source, Map<String, ActionProgram> cases, @Nullable ActionProgram fallback)
            implements ActionNode {
        public Switch {
            Objects.requireNonNull(source, "source");
            cases = Map.copyOf(Objects.requireNonNull(cases, "cases"));
        }
    }

    record Delay(long ticks) implements ActionNode {}

    record Return() implements ActionNode {
        public static final Return INSTANCE = new Return();
    }

    record SetVar(String key, CompiledText value, @Nullable CompiledMathExpr mathExpr) implements ActionNode {
        public SetVar {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }

        public SetVar(String key, CompiledText value) {
            this(key, value, null);
        }
    }

    record ToggleVar(String key) implements ActionNode {
        public ToggleVar {
            Objects.requireNonNull(key, "key");
        }
    }

    record IncVar(String key, double delta, boolean integerStep, double min, double max) implements ActionNode {
        public IncVar {
            Objects.requireNonNull(key, "key");
        }
    }

    record PlayerCmd(CompiledText command) implements ActionNode {
        public PlayerCmd {
            Objects.requireNonNull(command, "command");
        }
    }

    record ConsoleCmd(CompiledText command) implements ActionNode {
        public ConsoleCmd {
            Objects.requireNonNull(command, "command");
        }
    }

    record Message(CompiledText text) implements ActionNode {
        public Message {
            Objects.requireNonNull(text, "text");
        }
    }

    record ActionBar(CompiledText text) implements ActionNode {
        public ActionBar {
            Objects.requireNonNull(text, "text");
        }
    }

    record Title(
            CompiledText title,
            CompiledText subtitle,
            int fadeInTicks,
            int stayTicks,
            int fadeOutTicks
    ) implements ActionNode {
        public Title {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(subtitle, "subtitle");
        }
    }

    record Sound(
            CompiledText keyExpr,
            @Nullable AssetKey staticKey,
            CompiledText volumeExpr,
            float staticVolume,
            CompiledText pitchExpr,
            float staticPitch
    ) implements ActionNode {
        public Sound {
            Objects.requireNonNull(keyExpr, "keyExpr");
            Objects.requireNonNull(volumeExpr, "volumeExpr");
            Objects.requireNonNull(pitchExpr, "pitchExpr");
        }
    }

    /** Extension hook reserved for internal view-layer control actions in {@code aether-engine}. */
    non-sealed interface UiAction extends ActionNode {}
}
