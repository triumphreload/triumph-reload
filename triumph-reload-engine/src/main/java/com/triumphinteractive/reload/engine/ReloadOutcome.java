package com.triumphinteractive.reload.engine;

import java.time.Duration;
import java.util.Objects;
import com.triumphinteractive.reload.core.ReloadTier;

/**
 * The selected tier and observable result of one reload pipeline execution.
 *
 * @param tier final reload tier, including any escalation
 * @param applied whether the requested change was applied
 * @param detail human-readable result detail
 * @param duration total pipeline duration
 */
public record ReloadOutcome(ReloadTier tier, boolean applied, String detail, Duration duration) {
    /** Creates a validated reload outcome. */
    public ReloadOutcome {
        tier = Objects.requireNonNull(tier, "tier");
        detail = Objects.requireNonNull(detail, "detail");
        duration = Objects.requireNonNull(duration, "duration");
    }
}
