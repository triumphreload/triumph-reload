package com.triumphinteractive.reload.core;

import com.triumphinteractive.reload.core.InitializerClosures.Flow;
import com.triumphinteractive.reload.core.InitializerClosures.Kind;
import com.triumphinteractive.reload.core.InitializerClosures.Step;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;

/**
 * Follows the values of one method body that may be the initializing class or an instance of it.
 *
 * <p>An initializer can keep {@code this} in a variable, wrap it, or pass it on before it calls a method
 * on it. The result names every receiver, argument, field, and variable that each value reaches. An
 * unknown method may return its receiver or an argument, so its result still counts as that value.</p>
 */
final class SelfReferences {
    private final List<Step> steps;

    SelfReferences(final List<Step> steps) {
        this.steps = steps;
    }

    /** A followed value and the number of stack slots above it. */
    private record Position(int index, int above) {
    }

    /** Returns every place that every value of the method body reaches. */
    Set<Flow> flows() {
        final Set<Flow> flows = new LinkedHashSet<>();
        for (int index = 0; index < steps.size(); index++) {
            if (steps.get(index).value() != null) {
                follow(index + 1, steps.get(index).value(), flows);
            }
        }
        return flows;
    }

    private void follow(final int start, final String value, final Set<Flow> flows) {
        final Set<Position> visited = new HashSet<>();
        final Deque<Position> pending = new ArrayDeque<>();
        pending.add(new Position(start, 0));
        while (!pending.isEmpty()) {
            final Position position = pending.remove();
            if (position.index() >= steps.size() || !visited.add(position)) {
                continue;
            }
            final Step step = steps.get(position.index());
            final int next = position.index() + 1;
            final int above = position.above();
            if (step.kind() == Kind.GOTO) {
                pending.add(new Position(target(step.label()), above));
            } else if (step.pops() <= above) {
                final int remaining = above + step.pushes() - step.pops();
                if (step.kind() == Kind.JUMP) {
                    pending.add(new Position(target(step.label()), remaining));
                }
                if (step.kind() != Kind.END) {
                    pending.add(new Position(next, remaining));
                }
            } else if (step.kind() == Kind.DUPLICATE || step.kind() == Kind.SWAP || step.kind() == Kind.UNKNOWN) {
                for (final int copy : copies(step.opcode(), above)) {
                    pending.add(new Position(next, copy));
                }
            } else if (step.kind() == Kind.STORE && above == 0) {
                if (step.target() != null) {
                    flows.add(new Flow(value, step.target()));
                }
            } else if (step.kind() == Kind.REBIND) {
                // Only the closure itself is in the result, not its new owner.
                if (above == step.call().receiver()) {
                    pending.add(new Position(next, 0));
                }
            } else if (step.kind() == Kind.ADD) {
                // The collection is right below the result.
                pending.add(new Position(next, step.pushes()));
            } else if (step.call() != null && above == step.call().receiver()) {
                if (step.call().site() != null) {
                    flows.add(new Flow(value, step.call().site().receiver()));
                }
            } else if (step.call() != null && step.call().arguments() != null) {
                flows.add(new Flow(value, step.call().arguments()));
                if (step.call().callback() && step.keepsArguments()) {
                    pending.add(new Position(next, 0));
                }
            } else if (step.keepsArguments() || step.kind() == Kind.ARRAY_STORE && above == 0) {
                // The array, wrapper, or unknown result is now on top and may hold the value.
                pending.add(new Position(next, 0));
            }
        }
    }

    /** Returns where the value in a slot is after an instruction that only rearranges the stack. */
    private static int[] copies(final int opcode, final int above) {
        return switch (opcode) {
            case Opcodes.SWAP -> new int[] {1 - above};
            case Opcodes.DUP -> new int[] {0, 1};
            case Opcodes.DUP_X1 -> above == 0 ? new int[] {0, 2} : new int[] {above};
            case Opcodes.DUP_X2 -> above == 0 ? new int[] {0, 3} : new int[] {above};
            case Opcodes.DUP2 -> new int[] {above, above + 2};
            case Opcodes.DUP2_X1 -> above < 2 ? new int[] {above, above + 3} : new int[] {above};
            case Opcodes.DUP2_X2 -> above < 2 ? new int[] {above, above + 4} : new int[] {above};
            default -> new int[0];
        };
    }

    /**
     * Returns the constant strings that reach a call, by the index of the call and the stack slot.
     *
     * <p>A constant that only one branch provides is left out, because the call can then get another value.</p>
     *
     * @param texts constant strings by the index of the instruction that loads them
     */
    Map<List<Integer>, String> constants(final Map<Integer, String> texts) {
        final Map<List<Integer>, String> constants = new HashMap<>();
        texts.forEach((start, text) -> {
            int above = 0;
            for (int index = start + 1; index < steps.size(); index++) {
                final Step step = steps.get(index);
                if (step.kind() == Kind.GOTO || step.kind() == Kind.LABEL && above == 0) {
                    return;
                }
                if (step.pops() <= above) {
                    above += step.pushes() - step.pops();
                } else if (step.call() != null) {
                    constants.put(List.of(index, above), text);
                    return;
                } else if (step.opcode() != Opcodes.CHECKCAST) {
                    return;
                }
            }
        });
        return constants;
    }

    private int target(final Label label) {
        for (int index = 0; index < steps.size(); index++) {
            if (steps.get(index).kind() == Kind.LABEL && steps.get(index).label() == label) {
                return index;
            }
        }
        return steps.size();
    }
}
