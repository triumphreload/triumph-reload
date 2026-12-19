package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

final class GrailsLoopbackPortHandoffTest {
    @AfterEach
    void clearHolderProperty() {
        System.clearProperty(GrailsLoopbackPortHandoff.HOLDER_PROPERTY);
        System.clearProperty(GrailsLoopbackPortHandoff.SAMPLE_REWRITE_PROPERTY);
        GrailsLoopbackPortHandoff.resetForTests();
    }

    @Test
    void launchArgumentsRewritesPortAndForcesLoopbackAddress() {
        assertArrayEquals(
            new String[] {"--server.port=0", "--feature=true", "--server.address=127.0.0.1"},
            GrailsLoopbackPortHandoff.launchArgumentsForInternalBind(
                new String[] {"--server.port=8099", "--feature=true"}));
    }

    @Test
    void launchArgumentsLeaveAConfiguredWildcardAddressUnchanged() {
        final String[] original = {"--server.port=8099", "--server.address=0.0.0.0"};

        assertArrayEquals(original, GrailsLoopbackPortHandoff.launchArgumentsForInternalBind(original));
    }

    @Test
    void launchArgumentsLeaveArgumentsUnchangedWhenTheHolderIsDisabled() {
        System.setProperty(GrailsLoopbackPortHandoff.HOLDER_PROPERTY, "false");
        final String[] original = {"--server.port=8099", "--server.address=0.0.0.0"};

        assertArrayEquals(original, GrailsLoopbackPortHandoff.launchArgumentsForInternalBind(original));
    }

    @Test
    void launchArgumentsLeaveArgumentsWithoutAPortUnchanged() {
        final String[] original = {"--feature=true"};

        final String[] actual = GrailsLoopbackPortHandoff.launchArgumentsForInternalBind(original);

        assertArrayEquals(original, actual);
    }

    @Test
    void enableSampleRewriteRestoresThePreviousProperty() {
        System.setProperty(GrailsLoopbackPortHandoff.SAMPLE_REWRITE_PROPERTY, "false");
        try (GrailsLoopbackPortHandoff.SampleRewriteScope scope = GrailsLoopbackPortHandoff.enableSampleRewrite()) {
            assertNotNull(scope);
            assertEquals("true", System.getProperty(GrailsLoopbackPortHandoff.SAMPLE_REWRITE_PROPERTY));
        }
        assertEquals("false", System.getProperty(GrailsLoopbackPortHandoff.SAMPLE_REWRITE_PROPERTY));
    }

    @Test
    void bindPublicPortUsesACapturedPublicPortWhenArgumentsOmitIt() throws Exception {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test", Map.of(
                    "local.server.port", "1",
                    GrailsLoopbackPortHandoff.PUBLIC_PORT_PROPERTY, "8099")));
            context.refresh();

            try (GrailsLoopbackPortHolder holder = GrailsLoopbackPortHandoff.bindPublicPort(context, new String[0])) {
                assertEquals(8099, holder.publicPort());
                assertEquals(1, holder.backendPort());
            }
        }
    }

    @Test
    void bindPublicPortLeavesAMatchingInternalPortUnchanged() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("local.server.port", "8099")));
            context.refresh();

            assertNull(GrailsLoopbackPortHandoff.bindPublicPort(context, new String[] {"--server.port=8099"}));
        }
    }

    @Test
    void bindPublicPortFailsWhenTheLocalWebServerPortIsUnavailable() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.refresh();

            final IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
                GrailsLoopbackPortHandoff.bindPublicPort(context, new String[] {"--server.port=8099"}));
            assertEquals("Grails web server local port is unavailable", failure.getMessage());
        }
    }

    @Test
    void bindPublicPortFailsWhenThePublicPortIsOccupied() throws Exception {
        try (ServerSocket occupied = new ServerSocket(
                 0, 1, InetAddress.getByName(GrailsLoopbackPortHandoff.LOOPBACK_HOST));
             GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("local.server.port", "1")));
            context.refresh();

            final IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
                GrailsLoopbackPortHandoff.bindPublicPort(
                    context, new String[] {"--server.port=" + occupied.getLocalPort()}));
            assertEquals("Unable to bind Grails public loopback port " + occupied.getLocalPort(), failure.getMessage());
        }
    }
}
