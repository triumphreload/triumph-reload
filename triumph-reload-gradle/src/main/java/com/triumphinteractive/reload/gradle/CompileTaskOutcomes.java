package com.triumphinteractive.reload.gradle;

import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;
import org.gradle.tooling.events.FinishEvent;
import org.gradle.tooling.events.OperationCompletionListener;
import org.gradle.tooling.events.task.TaskFinishEvent;
import org.gradle.tooling.events.task.TaskOperationResult;
import org.gradle.tooling.events.task.TaskSkippedResult;
import org.gradle.tooling.events.task.TaskSuccessResult;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Remembers how the compile tasks of a build ended, so that the classes of a compiler that did not run
 * are never certified for sources that it did not compile.
 *
 * <p>A task can't ask for the state of another task when the configuration cache is used, and a task
 * that is up to date or skipped runs no action of its own that could record it. Gradle does report the
 * end of every task to a build service, including whether it was up to date, taken from the build cache,
 * without sources, or skipped. This is that service.</p>
 *
 * <p>Gradle delivers the reports on a thread of its own, shortly after each task ends. So a reader
 * waits for the tasks that it knows to be part of the build, see {@link #await}.</p>
 */
public abstract class CompileTaskOutcomes implements BuildService<BuildServiceParameters.None>, OperationCompletionListener {
    /** Names of the tasks that compile the sources which the engine reloads. */
    static final List<String> COMPILE_TASKS = List.of("compileJava", "compileGroovy");

    /** How a compile task ended. */
    enum Outcome {
        /** It compiled, or Gradle found its classes current, or took them from the build cache. */
        CLASSES_CURRENT,
        /** It has no sources. Gradle then removes the classes that it produced before. */
        NO_SOURCE,
        /** It was disabled or an {@code onlyIf} was false. Its classes can be of any earlier sources. */
        SKIPPED,
        /** It failed. */
        FAILED
    }

    private final Map<String, Outcome> outcomes = new ConcurrentHashMap<>();
    /** Compile tasks that had {@code failOnError = false} at some point while they ran in this build. */
    private final Set<String> lenient = ConcurrentHashMap.newKeySet();
    /** Compile tasks that started to run in this build with classes of a strict compiler only, or with none. */
    private final Set<String> startedFromStrictClasses = ConcurrentHashMap.newKeySet();
    private final Object arrival = new Object();

    @Override
    public void onFinish(final FinishEvent event) {
        if (!(event instanceof TaskFinishEvent finished)) {
            return;
        }
        final String path = finished.getDescriptor().getTaskPath();
        if (!COMPILE_TASKS.contains(path.substring(path.lastIndexOf(':') + 1))) {
            return;
        }
        outcomes.put(path, outcome(finished.getResult()));
        synchronized (arrival) {
            arrival.notifyAll();
        }
    }

    static Outcome outcome(final TaskOperationResult result) {
        if (result instanceof TaskSuccessResult) {
            return Outcome.CLASSES_CURRENT;
        }
        if (result instanceof TaskSkippedResult skipped) {
            // Gradle names only this skip NO-SOURCE. A task that is disabled or has a false onlyIf is SKIPPED.
            return "NO-SOURCE".equals(skipped.getSkipMessage()) ? Outcome.NO_SOURCE : Outcome.SKIPPED;
        }
        return Outcome.FAILED;
    }

    /**
     * Forgets earlier outcomes of these tasks, before they run.
     *
     * @param paths build tree paths of tasks
     */
    void forget(final Collection<String> paths) {
        paths.forEach(outcomes::remove);
        lenient.removeAll(paths);
        startedFromStrictClasses.removeAll(paths);
    }

    /**
     * Notes what {@link CompilerStrictness} found of a compile task before its first action.
     *
     * <p>An incremental compilation keeps the classes of the sources that did not change. So a run can
     * vouch for all classes of the task only when those that it started from were already vouched for.</p>
     *
     * @param path build tree path of the task
     * @param strictClasses whether all classes that the task has now are those of a compiler that failed
     *     on errors, or it has none
     */
    void started(final String path, final boolean strictClasses) {
        if (strictClasses) {
            startedFromStrictClasses.add(path);
        } else {
            startedFromStrictClasses.remove(path);
        }
    }

    /**
     * Returns what the first sample of this run of a compile task found, see {@link #started}.
     *
     * @param path build tree path of the task
     * @return false also when the task did not start in this build
     */
    boolean startedFromStrictClasses(final String path) {
        return startedFromStrictClasses.contains(path);
    }

    /**
     * Notes what {@link CompilerStrictness} saw of a compile task between two of its actions.
     *
     * <p>Gradle reports such a task as a success also when its compilation failed, so this is the only
     * trace in the build of a script that sets the option when the task already runs.</p>
     *
     * @param path build tree path of the task
     * @param now whether {@code failOnError} is false in one of its options at this point
     * @return whether it was false at this or at an earlier point of this run of the task
     */
    boolean toleratedErrors(final String path, final boolean now) {
        if (now) {
            lenient.add(path);
        }
        return lenient.contains(path);
    }

    /**
     * Returns the tasks that had {@code failOnError = false} while they ran in this build.
     *
     * @param paths build tree paths of the tasks, in the order to report them
     * @return those of them that tolerated compilation errors
     */
    List<String> toleratedErrors(final List<String> paths) {
        return paths.stream().filter(lenient::contains).toList();
    }

    /**
     * Returns how tasks ended that are part of this build and have already run.
     *
     * @param paths build tree paths of the tasks, in the order to report them
     * @param timeout how long to wait for the reports of Gradle. They normally arrive within milliseconds
     * @return the outcome by path. A task whose report did not arrive has none, and is then not to be trusted
     */
    Map<String, Outcome> await(final List<String> paths, final Duration timeout) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (arrival) {
            while (!outcomes.keySet().containsAll(paths)) {
                final long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    arrival.wait(Math.max(1L, remaining / 1_000_000L));
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        final Map<String, Outcome> reported = new LinkedHashMap<>();
        for (final String path : paths) {
            reported.put(path, outcomes.get(path));
        }
        return reported;
    }
}
