package com.triumphinteractive.reload.core;

import java.util.List;
import java.util.Objects;

/**
 * The structural differences between two class declaration shapes.
 *
 * <p>Any reported difference requires fail-upward handling, so callers must not use an
 * in-place reload when {@link #structural()} is {@code true}.</p>
 *
 * @param structural whether the class shape changed structurally
 * @param reasons deterministic human-readable explanations for structural changes
 */
public record ShapeDelta(boolean structural, List<String> reasons) {
    /**
     * Creates a delta with immutable reasons.
     */
    public ShapeDelta {
        reasons = List.copyOf(Objects.requireNonNull(reasons, "reasons"));
    }

    /**
     * Returns the canonical no-change delta.
     *
     * @return a non-structural delta with no reasons
     */
    public static ShapeDelta none() {
        return new ShapeDelta(false, List.of());
    }
}
