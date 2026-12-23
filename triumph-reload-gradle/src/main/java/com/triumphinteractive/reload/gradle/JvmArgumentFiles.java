package com.triumphinteractive.reload.gradle;

import org.gradle.api.GradleException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads the argument files among JVM arguments ({@code @file}) as the {@code java} launcher does, so
 * that an option in such a file is judged like one that the task names itself.
 *
 * <p>The launcher replaces an argument {@code @file} by the arguments in that file before it starts the
 * JVM. A {@code -javaagent} in the file is then an agent of the JVM like any other, in the position of
 * the {@code @file} argument. The rules here are those of {@code libjli/args.c} in JDK 21 and JDK 25,
 * which the launchers of JBR 21.0.11 and JBR 25.0.4.1 follow when they are run:</p>
 *
 * <ul>
 * <li>An argument that starts with {@code @} names a file, relative to the working directory of the JVM.
 * A single {@code @} is an ordinary argument, and {@code @@name} stands for the argument {@code @name}.</li>
 * <li>After {@code --disable-@files}, on the command line or in a file, no later argument is expanded.</li>
 * <li>Arguments in a file are separated by spaces, tabs, form feeds, and line ends. A {@code #} where an
 * argument would start begins a comment that ends with the line.</li>
 * <li>Single or double quotes keep white space and {@code #} in an argument, and can enclose a part of
 * it. Only inside quotes, a backslash escapes the next character ({@code \n}, {@code \r}, {@code \t},
 * and {@code \f} are the control characters), and a backslash at the end of a line continues the
 * argument on the next line, without the white space that starts it.</li>
 * <li>A launcher does not expand an {@code @file} that it finds inside a file. It takes it as it is,
 * which makes it the main class or the value of the option before it.</li>
 * </ul>
 *
 * <p>Where a launcher is lenient about a file that is damaged or written to mislead, this reader
 * refuses the file, because what the JVM makes of it is then hard to predict: a quote that is not
 * closed on its line, a {@code #} inside an argument (the launcher drops the text before it, or joins
 * it to the next argument, depending on where its read buffer ends), a NUL or Ctrl-Z character, and an
 * argument that names another file. A file that can't be read is refused too. The JVM would not
 * start with it either.</p>
 */
final class JvmArgumentFiles {
    /** The launcher option after which it expands no further argument file. */
    static final String DISABLE = "--disable-@files";

    /** Far above any real argument file, and small enough to read into memory. */
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    private JvmArgumentFiles() {
    }

    /**
     * JVM arguments with their argument files replaced by what those contain.
     *
     * @param arguments the arguments as the JVM gets them, in command line order
     * @param agentFiles the {@code @file} arguments that added a Java agent or a HotswapAgent option,
     *     as the task names them
     */
    record Expansion(List<String> arguments, List<String> agentFiles) {
        /**
         * Adds to a failure about the arguments where the agents come from that the task does not name
         * itself. Without it, the build shows an agent that is nowhere in the build script.
         */
        GradleException explain(final GradleException failure) {
            if (agentFiles.isEmpty()) {
                return failure;
            }
            return new GradleException(failure.getMessage() + " The JVM reads the argument files among its"
                + " arguments, and Java agent options come from " + String.join(" and ", agentFiles) + ".", failure);
        }
    }

    /**
     * Expands the argument files among JVM arguments.
     *
     * @param taskPath path of the task, for messages
     * @param arguments JVM arguments in command line order
     * @param workingDirectory working directory of the JVM, against which the launcher resolves a file
     * @return the arguments that the JVM gets
     * @throws GradleException when a file can't be read, or the JVM could read it in another way than
     *     this reader
     */
    static Expansion expand(final String taskPath, final List<String> arguments, final Path workingDirectory) {
        final List<String> expanded = new ArrayList<>(arguments.size());
        final Set<String> agentFiles = new LinkedHashSet<>();
        boolean expanding = true;
        for (final String argument : arguments) {
            if (!expanding || !namesFile(argument)) {
                expanded.add(argument);
                expanding &= !DISABLE.equals(argument);
            } else if (argument.startsWith("@@")) {
                expanded.add(argument.substring(1));
            } else {
                for (final String token : read(taskPath, argument, workingDirectory)) {
                    if (namesFile(token)) {
                        throw new GradleException(taskPath + ": the JVM argument file " + argument + " contains the"
                            + " argument " + token + ". A JVM does not read an argument file that is named inside"
                            + " an argument file: it takes that argument as it is, as the main class or as the"
                            + " value of the option before it. Name every argument file among the JVM arguments"
                            + " of the task.");
                    }
                    expanded.add(token);
                    expanding &= !DISABLE.equals(token);
                    if (isAgentOption(token)) {
                        agentFiles.add(argument);
                    }
                }
            }
        }
        return new Expansion(List.copyOf(expanded), List.copyOf(agentFiles));
    }

    /** A single {@code @} is an argument of its own, not a file without a name. */
    private static boolean namesFile(final String argument) {
        return argument.length() > 1 && argument.charAt(0) == '@';
    }

    static boolean isAgentOption(final String argument) {
        return argument.startsWith("-javaagent:") || argument.startsWith("-XX:HotswapAgent");
    }

    private static List<String> read(final String taskPath, final String argument, final Path workingDirectory) {
        final String refused = taskPath + ": Triumph Reload can't check the JVM argument file " + argument;
        final byte[] content;
        try {
            final Path file = workingDirectory.resolve(argument.substring(1));
            try (InputStream input = Files.newInputStream(file)) {
                content = input.readNBytes(MAX_BYTES + 1);
            }
        } catch (final IOException | InvalidPathException | SecurityException unreadable) {
            // The cause has the reason. The path is that of the build, and holds no option of an agent.
            throw new GradleException(refused + ", because it can't be read from the working directory "
                + workingDirectory + ". The JVM takes its options from that file, and would not start without"
                + " it.", unreadable);
        }
        if (content.length > MAX_BYTES) {
            throw new GradleException(refused + ", because it is larger than " + MAX_BYTES + " bytes.");
        }
        try {
            return tokens(content);
        } catch (final IllegalArgumentException misleading) {
            throw new GradleException(refused + ", because " + misleading.getMessage() + ". A JVM can read such a"
                + " file in another way than it looks, so the launch is not started.", misleading);
        }
    }

    private enum State { FIND_NEXT, IN_COMMENT, IN_QUOTE, IN_ESCAPE, SKIP_LEAD_WS, IN_TOKEN }

    /**
     * Splits the content of an argument file. This is {@code nextToken} and {@code readArgFile} of the
     * launcher, state by state, except where the class comment says that a file is refused.
     *
     * @param content bytes of the file. The launcher reads bytes too, and every character with a meaning
     *     is ASCII, so a byte of a multi-byte character is never taken for one
     * @return the arguments, decoded as the JVM decodes its command line
     * @throws IllegalArgumentException with the reason, when the file is refused
     */
    static List<String> tokens(final byte[] content) {
        for (final byte character : content) {
            if (character == 0 || character == 0x1A) {
                throw new IllegalArgumentException("it contains a NUL or Ctrl-Z character, as a binary or UTF-16"
                    + " file does");
            }
        }
        // One character for each byte, so that the text can be cut where the bytes are.
        final String text = new String(content, StandardCharsets.ISO_8859_1);
        final List<String> tokens = new ArrayList<>();
        final List<String> parts = new ArrayList<>();
        State state = State.FIND_NEXT;
        char quote = '"';
        int anchor = 0;
        final int end = text.length();
        int next = 0;
        scan:
        for (; next < end; next++) {
            char character = text.charAt(next);
            if (state == State.FIND_NEXT || state == State.SKIP_LEAD_WS) {
                while (isSeparator(character)) {
                    next++;
                    if (next >= end) {
                        break scan;
                    }
                    character = text.charAt(next);
                }
                state = state == State.FIND_NEXT ? State.IN_TOKEN : State.IN_QUOTE;
                anchor = next;
            } else if (state == State.IN_ESCAPE) {
                if (character == '\n' || character == '\r') {
                    state = State.SKIP_LEAD_WS;
                } else {
                    parts.add(String.valueOf(switch (character) {
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        case 'f' -> '\f';
                        default -> character;
                    }));
                    state = State.IN_QUOTE;
                }
                anchor = next + 1;
                continue;
            } else if (state == State.IN_COMMENT) {
                while (character != '\n' && character != '\r') {
                    next++;
                    if (next >= end) {
                        break scan;
                    }
                    character = text.charAt(next);
                }
                anchor = next + 1;
                state = State.FIND_NEXT;
                continue;
            }
            switch (character) {
                case ' ', '\t', '\f', '\n', '\r' -> {
                    if (state == State.IN_QUOTE) {
                        if (character == '\n' || character == '\r') {
                            // The launcher ends the argument here. Whoever wrote the quote meant something else.
                            throw new IllegalArgumentException("a quote is not closed on its line");
                        }
                        continue;
                    }
                    parts.add(text.substring(anchor, next));
                    tokens.add(decoded(parts));
                    parts.clear();
                    state = State.FIND_NEXT;
                }
                case '#' -> {
                    if (state == State.IN_QUOTE) {
                        continue;
                    }
                    if (!parts.isEmpty() || anchor != next) {
                        throw new IllegalArgumentException("a # follows the text of an argument without white space"
                            + " between them. Put the # in quotes if it belongs to the argument");
                    }
                    state = State.IN_COMMENT;
                    anchor = next + 1;
                }
                case '\\' -> {
                    if (state != State.IN_QUOTE) {
                        continue;
                    }
                    parts.add(text.substring(anchor, next));
                    state = State.IN_ESCAPE;
                    anchor = next + 1;
                }
                case '\'', '"' -> {
                    if (state == State.IN_QUOTE && quote != character) {
                        continue;
                    }
                    if (anchor != next) {
                        parts.add(text.substring(anchor, next));
                    }
                    anchor = next + 1;
                    if (state == State.IN_TOKEN) {
                        quote = character;
                        state = State.IN_QUOTE;
                    } else {
                        state = State.IN_TOKEN;
                    }
                }
                default -> { }
            }
        }
        if (state == State.IN_QUOTE || state == State.IN_ESCAPE || state == State.SKIP_LEAD_WS) {
            throw new IllegalArgumentException("a quote is not closed at the end of the file");
        }
        if (state == State.IN_TOKEN) {
            if (anchor < end) {
                parts.add(text.substring(anchor, end));
            }
            // As the launcher: an argument that ends with the file counts only when it has a part.
            if (!parts.isEmpty()) {
                tokens.add(decoded(parts));
            }
        }
        return tokens;
    }

    private static boolean isSeparator(final char character) {
        return character == ' ' || character == '\n' || character == '\r' || character == '\t' || character == '\f';
    }

    private static String decoded(final List<String> parts) {
        return new String(String.join("", parts).getBytes(StandardCharsets.ISO_8859_1), NATIVE);
    }

    /** The encoding in which a JVM reads its command line, and so the bytes of an argument file. */
    private static final Charset NATIVE = nativeCharset();

    private static Charset nativeCharset() {
        for (final String property : List.of("native.encoding", "sun.jnu.encoding")) {
            final String name = System.getProperty(property);
            try {
                if (name != null && !name.isBlank()) {
                    return Charset.forName(name);
                }
            } catch (final IllegalArgumentException unknown) {
                // Then the next one. Only the text of a message depends on it, never whether an option is found.
            }
        }
        return Charset.defaultCharset();
    }
}
