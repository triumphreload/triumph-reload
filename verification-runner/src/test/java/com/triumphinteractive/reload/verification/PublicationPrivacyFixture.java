package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

public final class PublicationPrivacyFixture {
    private PublicationPrivacyFixture() {
    }

    public static void assertAccepted(final Path root, final List<Path> files) throws IOException {
        assertEquals(List.of(), new PublicationPrivacyChecker(ignored -> files).findings(root));
    }
}
