package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Roots are plain strings here, so the POSIX cases also run on Windows, where a file name can't contain
 * a semicolon.
 */
class SourceRootsPropertyTest {
    private String previousEncoded;
    private String previousPlain;

    @BeforeEach
    void rememberProperties() {
        previousEncoded = System.getProperty(SourceRootsProperty.ENCODED_NAME);
        previousPlain = System.getProperty(SourceRootsProperty.NAME);
        System.clearProperty(SourceRootsProperty.ENCODED_NAME);
        System.clearProperty(SourceRootsProperty.NAME);
    }

    @AfterEach
    void restoreProperties() {
        restore(SourceRootsProperty.ENCODED_NAME, previousEncoded);
        restore(SourceRootsProperty.NAME, previousPlain);
    }

    private static void restore(final String name, final String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    @Test
    void aRootThatContainsASemicolonStaysOneRoot() {
        final List<String> roots = List.of(
            "/home/dev/work;2026/app/src/main/java",
            "/home/dev/work;2026/app/src/main/resources");

        final String encoded = SourceRootsProperty.encode(roots);

        assertEquals("/home/dev/work%3B2026/app/src/main/java;/home/dev/work%3B2026/app/src/main/resources", encoded);
        assertEquals(roots, SourceRootsProperty.decode(encoded));
        assertEquals(4, SourceRootsProperty.read(null, String.join(";", roots)).orElseThrow().size(),
            "the plain form splits such a root, which is why the plugin no longer writes it");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/srv/app/src/main/java",
        "C:\\Users\\dev\\app\\src\\main\\java",
        "/srv/100%/src",
        "/srv/%3B/src",
        "/srv/%25/src",
        "/srv/a%;b/src",
        ";",
        "%",
        ";;%%;",
        "/srv/with space/and=equals/src",
        "/srv/\u00e9t\u00e9/src"
    })
    void everyRootSurvivesTheRoundTripNextToOthers(final String root) {
        assertEquals(List.of(root), SourceRootsProperty.decode(SourceRootsProperty.encode(List.of(root))));
        final List<String> several = List.of("/first", root, "/last;");
        assertEquals(several, SourceRootsProperty.decode(SourceRootsProperty.encode(several)));
    }

    @Test
    void ordinaryRootsAreWrittenUnchanged() {
        assertEquals("C:\\app\\src\\main\\java;C:\\app\\src\\main\\resources", SourceRootsProperty.encode(
            List.of("C:\\app\\src\\main\\java", "C:\\app\\src\\main\\resources")));
    }

    @Test
    void theEncodedPropertyWinsAndThePlainOneStillWorksAlone() {
        assertEquals(Optional.empty(), SourceRootsProperty.configured());
        assertFalse(SourceRootsProperty.isSet());
        final IllegalStateException missing = assertThrows(IllegalStateException.class, SourceRootsProperty::required);
        assertTrue(missing.getMessage().contains(SourceRootsProperty.ENCODED_NAME), missing::getMessage);
        assertTrue(missing.getMessage().contains(SourceRootsProperty.NAME), missing::getMessage);

        System.setProperty(SourceRootsProperty.NAME, "/plain/one;/plain/two");
        assertTrue(SourceRootsProperty.isSet());
        assertEquals(List.of("/plain/one", "/plain/two"), SourceRootsProperty.required());

        System.setProperty(SourceRootsProperty.ENCODED_NAME, "/encoded/a%3Bb;/encoded/c%25");
        assertEquals(List.of("/encoded/a;b", "/encoded/c%"), SourceRootsProperty.required());

        System.setProperty(SourceRootsProperty.ENCODED_NAME, " ");
        assertEquals(List.of("/plain/one", "/plain/two"), SourceRootsProperty.required(),
            "a blank encoded value is not a configuration");
    }

    @Test
    void aPlainRootIsNeverDecoded() {
        assertEquals(List.of("/srv/100%25/src", "/srv/a%3Bb"),
            SourceRootsProperty.read(null, "/srv/100%25/src;/srv/a%3Bb").orElseThrow());
        assertEquals(Optional.empty(), SourceRootsProperty.read(null, " "));
        assertEquals(Optional.empty(), SourceRootsProperty.read("", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/app/src;;/app/resources",
        ";/app/src;/app/resources",
        "/app/src;/app/resources;",
        ";;/app/src;;;/app/resources;;",
        "/app/src; ;/app/resources",
        "/app/src;\t;  ;/app/resources; "
    })
    void blankEntriesOfThePlainFormAreSkippedAndNeverNameTheWorkingDirectory(final String plain) {
        final List<String> roots = SourceRootsProperty.read(null, plain).orElseThrow();

        assertEquals(List.of("/app/src", "/app/resources"), roots);
        final java.nio.file.Path workingDirectory = java.nio.file.Path.of("").toAbsolutePath().normalize();
        for (final String root : roots) {
            assertFalse(root.isBlank());
            assertFalse(workingDirectory.equals(java.nio.file.Path.of(root).toAbsolutePath().normalize()), plain);
        }

        // The same list reaches every reader of the property: the attachers, the launcher, and the browser.
        System.setProperty(SourceRootsProperty.NAME, plain);
        assertEquals(roots, SourceRootsProperty.required());
        assertEquals(Optional.of(roots), SourceRootsProperty.configured());
    }

    @ParameterizedTest
    @ValueSource(strings = {";", ";;", ";;;", " ; ", " ;\t; ", " ", "   ", ""})
    void aPlainValueWithoutAnyRootIsNotAConfiguration(final String plain) {
        assertEquals(Optional.empty(), SourceRootsProperty.read(null, plain));

        System.setProperty(SourceRootsProperty.NAME, plain);
        // Not set either: a caller that asks this before it takes over the launch must not do so here.
        assertFalse(SourceRootsProperty.isSet(), "'" + plain + "'");
        assertEquals(Optional.empty(), SourceRootsProperty.configured());
        // A launch that must have roots stops here. It never falls back to the working directory.
        assertThrows(IllegalStateException.class, SourceRootsProperty::required);

        // A blank encoded value next to it changes nothing.
        System.setProperty(SourceRootsProperty.ENCODED_NAME, "  ");
        assertFalse(SourceRootsProperty.isSet(), "'" + plain + "'");
        assertEquals(Optional.empty(), SourceRootsProperty.configured());
    }

    @Test
    void isSetAgreesWithTheReaderOfTheRoots() {
        final String[] values = {null, "", "   ", ";;;", " ;\t; ", "/app/src", "/app/src;;", ";/app/src", "/a%3Bb;/c%25"};
        for (final String encoded : values) {
            for (final String plain : values) {
                boolean rejected = false;
                Optional<List<String>> roots = Optional.empty();
                try {
                    roots = SourceRootsProperty.read(encoded, plain);
                } catch (final IllegalArgumentException damaged) {
                    rejected = true;
                }
                // Set exactly when there are roots to use, or damage that the reader must report.
                assertEquals(roots.isPresent() || rejected, SourceRootsProperty.isSet(encoded, plain),
                    "encoded '" + encoded + "', plain '" + plain + "'");
            }
        }
    }

    @Test
    void aDamagedEncodedValueIsSetSoThatItsReaderReportsIt() {
        System.setProperty(SourceRootsProperty.ENCODED_NAME, ";;;");
        assertTrue(SourceRootsProperty.isSet());
        assertThrows(IllegalArgumentException.class, SourceRootsProperty::configured);
        assertThrows(IllegalArgumentException.class, SourceRootsProperty::required);
    }

    @Test
    void aLiteralPercentSurvivesInThePlainFormNextToBlankEntries() {
        assertEquals(List.of("/srv/100%/src", "/srv/%3B/a%25b", "C:\\50%\\src", "%"),
            SourceRootsProperty.read(null, ";/srv/100%/src;;/srv/%3B/a%25b;C:\\50%\\src; ;%;").orElseThrow());
        // Only blank entries are dropped. The text of a root is never trimmed or changed.
        assertEquals(List.of("/srv/a b", " /srv/c", "/srv/d "),
            SourceRootsProperty.read(null, "/srv/a b; /srv/c;;/srv/d ").orElseThrow());
    }

    @Test
    void theEncodedFormStillRejectsAnEmptyRootInsteadOfSkippingIt() {
        // The plugin writes this form, so an empty root in it is damage, not a typing habit.
        assertThrows(IllegalArgumentException.class, () -> SourceRootsProperty.read("/app/src;;/app/resources", null));
        assertThrows(IllegalArgumentException.class,
            () -> SourceRootsProperty.read("/app/src;", "/plain/is/not/a/fallback"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/srv/100%/src", "/srv/%2F", "/srv/%3", "/srv/%", "/a;;/b", ";/a", "/a;", "%zz"})
    void aDamagedEncodedValueIsRejectedRatherThanGuessed(final String damaged) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
            () -> SourceRootsProperty.decode(damaged));
        assertTrue(failure.getMessage().contains(SourceRootsProperty.ENCODED_NAME), failure::getMessage);
    }

    @Test
    void lowerCaseEscapesAreAccepted() {
        assertEquals(List.of("/a;b"), SourceRootsProperty.decode("/a%3bb"));
    }

    @Test
    void emptyInputIsRejectedWhenEncoding() {
        assertThrows(IllegalArgumentException.class, () -> SourceRootsProperty.encode(List.of()));
        assertThrows(IllegalArgumentException.class, () -> SourceRootsProperty.encode(List.of("/a", "")));
        assertThrows(NullPointerException.class, () -> SourceRootsProperty.encode(null));
    }
}
