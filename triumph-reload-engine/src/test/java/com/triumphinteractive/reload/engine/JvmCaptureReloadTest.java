package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.ClassFileTransformer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class JvmCaptureReloadTest {
    @TempDir Path directory;

    @Test
    void rejectedReloadNeverCapturesOrChangesAnonymousAndNestMetadata() throws Exception {
        probe("metadata");
    }

    @Test
    void enhancedCompanionParameterRenameUpdatesReflection() throws Exception {
        probe("parameters");
    }

    @Test
    void foreignRedefinitionAfterJvmSuccessLeavesEvidenceUnknown() throws Exception {
        probe("foreign-commit");
    }

    @Test
    void parentBodyEditKeepsUnchangedSubclassEvidence() throws Exception {
        probe("inherited-companion");
    }

    @Test
    void parentMethodAdditionNeverRedefinesExternallyStaleSubclassBytes() throws Exception {
        probe("stale-dependent");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cached-2", "cached-3", "uncached-2", "body-2", "body-3", "window-2", "window-3"})
    void jacksonCacheVetoRunsBeforeEnhancedMutation(final String scenario) throws Exception {
        probe("jackson-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"accessor-2", "accessor-3", "creator-2", "creator-3",
        "object-2", "object-3"})
    void jacksonPropertyGraphVetoRunsOnJbr(final String scenario) throws Exception {
        probe("graph-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"rootserializer-2", "rootserializer-3",
        "interface-2", "interface-3", "bundle-2", "bundle-3"})
    void jacksonRoundFourVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundfour-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"builder-2", "builder-3", "constructor-2"})
    void jacksonRoundFiveVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundfive-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"foreign-before", "foreign-callback", "foreign-companion-callback",
        "foreign-rebuild", "foreign-rebuild-failed"})
    void invalidationAcrossMutationAndCallbacksCannotReportSuccess(final String scenario) throws Exception {
        probe(scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2-false", "3-false", "2-true", "3-true"})
    void jacksonRoundNineIdentityVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundnine-" + scenario);
    }

    @Test
    void jacksonRoundElevenClassIntrospectorVetoRunsOnJbr() throws Exception {
        probe("roundeleven");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonRoundTwelvePrebuiltSerializerVetoRunsOnJbr(final int version) throws Exception {
        probe("roundtwelve-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonRoundThirteenValueInstantiatorVetoRunsOnJbr(final int version) throws Exception {
        probe("roundthirteen-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonRoundFourteenKeyDeserializerVetoRunsOnJbr(final int version) throws Exception {
        probe("roundfourteen-" + version);
    }

    @Test
    void jacksonRoundFifteenDefaultKeySerializerVetoRunsOnJbr() throws Exception {
        probe("roundfifteen");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"list", "map", "handler"})
    void jacksonRoundSixteenRetainedSerializerVetoRunsOnJbr(final String kind) throws Exception {
        probe("roundsixteen-" + kind);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"handlerSerialization-3", "nullValue-3", "nullKey-3",
        "moduleSerializer-2", "moduleSerializer-3", "moduleDeserializer-2", "moduleDeserializer-3"})
    void jacksonRoundSeventeenRetainedConfigurationVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundseventeen-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"moduleSerializer", "moduleDeserializer", "typeModifier", "resolver"})
    void jacksonRoundEighteenRetainedConfigurationVetoRunsOnJbr(final String kind) throws Exception {
        probe("roundeighteen-" + kind);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"resolver-3", "problemHandler-2", "problemHandler-3"})
    void jacksonRoundNineteenRetainedDeserializationConfigurationVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundnineteen-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonRoundTwentyPropertyNamingVetoRunsOnJbr(final int version) throws Exception {
        probe("roundtwenty-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"filter-2", "writer-2", "writer-3"})
    void jacksonRoundTwentyOneRetainedSerializationStateVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundtwentyone-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"reader-2", "reader-3", "moduleResolver-2"})
    void jacksonRoundTwentyTwoRetainedDeserializationStateVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundtwentytwo-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"injectable-2", "injectable-3"})
    void jacksonRoundTwentyThreeInjectableReaderVetoRunsOnJbr(final String scenario) throws Exception {
        probe("roundtwentytwo-" + scenario);
    }

    @Test
    void jacksonRoundTwentyFourCustomContextVetoRunsOnJbr() throws Exception {
        probe("roundtwentytwo-context-2");
    }

    @Test
    void jacksonRoundTwentyFiveCustomContextVetoRunsOnJbr() throws Exception {
        probe("roundtwentytwo-context-3");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"customSerialization-3", "serializerSnapshot-2", "serializerSnapshot-3"})
    void jacksonRetainedSerializationReloadNeverReportsStaleSuccessOnJbr(final String scenario) throws Exception {
        probe("jackson-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"mapper-2", "generator-2", "generator-3", "resolver-2", "resolver-3",
        "dateFormat-2", "dateFormat-3"})
    void jacksonRetainedMapperOrIdentityGeneratorWriterVetoesOnJbr(final String scenario) throws Exception {
        probe("retainedcollaborator-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"objectMapper-2", "jsonMapper-2", "jsonMapper-3"})
    void jacksonModuleConverterRetainingWriterVetoesOnJbr(final String scenario) throws Exception {
        probe("retainedconverter-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"pretty", "iterableWriter", "mapWriter", "iterableReader", "inclusion-2", "inclusion-3", "typeWrapped"})
    void jacksonOpaqueRetainedSerializationStateVetoesOnJbr(final String scenario) throws Exception {
        probe("opaqueserialization-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"objectIndenter-2", "objectIndenter-3", "arrayIndenter-2", "arrayIndenter-3",
        "typeDeserializer-2", "typeDeserializer-3", "readerGenerator-2", "readerGenerator-3", "attributes-2", "attributes-3"})
    void jacksonRetainedPolicyExtensionsVetoOnJbr(final String scenario) throws Exception {
        probe("policyextension-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"generator-2", "generator-3", "node-2", "node-3", "enum-2", "enum-3"})
    void jacksonRetainedFactoryExtensionsVetoOnJbr(final String scenario) throws Exception {
        probe("factoryextension-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"visibility-2", "visibility-3", "timeZone-2", "timeZone-3",
        "formatterZone-2", "formatterZone-3"})
    void jacksonRetainedVisibilityOrTimeZoneWriterVetoesOnJbr(final String scenario) throws Exception {
        probe("visibilityzone-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"format-2", "format-3", "defaultFormat-3", "subtype-2", "subtype-3"})
    void jacksonRetainedFormatOrSubtypeWriterVetoesOnJbr(final String scenario) throws Exception {
        probe("formatsubtype-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"validator-2", "validator-3", "write-2", "write-3", "read-2", "read-3",
        "defaultInclude-2", "defaultInclude-3", "provider-3"})
    void jacksonUncheckedCollaboratorsRetainingWriterVetoOnJbr(final String scenario) throws Exception {
        probe("uncheckedcollaborator-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ignorals-2", "ignorals-3", "separator-2", "separator-3"})
    void jacksonRetainedIgnoralsAndRootSeparatorVetoOnJbr(final String scenario) throws Exception {
        probe("ignoralsseparator-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"default-2", "default-3", "type-2", "type-3"})
    void jacksonSetterRetainingWriterVetoesOnJbr(final String scenario) throws Exception {
        probe("setterwriter-" + scenario);
    }

    @Test
    void jacksonConverterRetainingWriterVetoesOnJbr() throws Exception {
        probe("converterwriter");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2-object", "3-object", "2-generic", "3-generic", "2-serializable"})
    void jacksonErasedConverterWriterVetoesOnJbr(final String scenario) throws Exception {
        probe("erasedconverter-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonOpaqueRootNameVetoesOnJbr(final int version) throws Exception {
        probe("opaquerootname-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"wrapper", "hash-2", "hash-3", "immutable-2", "immutable-3"})
    void jacksonStaleSuccessOwnershipVetoesOnJbr(final String scenario) throws Exception {
        probe("staleownership-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2-direct", "3-direct", "2-chain", "3-chain", "2-property", "3-property"})
    void jacksonStaleSuccessNameTransformerVetoesOnJbr(final String scenario) throws Exception {
        probe("staletransformer-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonStaleSuccessTypeFactoryVetoesOnJbr(final int version) throws Exception {
        probe("staletypefactory-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"list-2", "list-3", "map-2", "map-3", "array-2", "array-3"})
    void jacksonOrdinaryOwnershipContainersVetoOnJbr(final String scenario) throws Exception {
        probe("ordinaryownership-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2-_properties", "3-_properties", "2-_creatorProperties", "3-_creatorProperties"})
    void jacksonUnwrappedHandlerListsVetoOnJbr(final String scenario) throws Exception {
        probe("unwrappedlists-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2-serializer", "3-serializer", "2-writer", "3-writer"})
    void jacksonAtomicReferenceOwnershipVetoesOnJbr(final String scenario) throws Exception {
        probe("atomicownership-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonCustomJsonValueAccessorVetoesOnJbr(final int version) throws Exception {
        probe("customaccessor-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonUnknownTargetLayoutVetoesOnJbr(final int version) throws Exception {
        probe("unknowntarget-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"key-2", "key-3", "advised-2", "advised-3", "facade-2", "facade-3"})
    void jacksonReviewedRetainedStateVetoesOnJbr(final String scenario) throws Exception {
        probe("reviewedstate-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"factory", "datatype-2-serialization", "datatype-3-serialization"})
    void jacksonUnverifiedConfigurationVetoesOnJbr(final String scenario) throws Exception {
        probe("unverifiedconfiguration-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"optional-writer-2", "optional-writer-3", "optional-mapper-2",
        "optional-mapper-3", "package-serializer-2", "package-serializer-3", "factory-json-2", "factory-mapping-2"})
    void jacksonReviewedStaleSuccessHolesVetoOnJbr(final String scenario) throws Exception {
        probe("reviewedholes-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2-event", "3-event", "2-beanWrapper", "3-beanWrapper"})
    void jacksonSpringRetainedStateWrappersVetoOnJbr(final String scenario) throws Exception {
        probe("springwrapper-" + scenario);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonSpringMulticasterWriterVetoesOnJbr(final int version) throws Exception {
        probe("springmulticaster-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonSpringRequestHandledEventWriterVetoesOnJbr(final int version) throws Exception {
        probe("springrequestevent-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonSpringFieldErrorWriterVetoesOnJbr(final int version) throws Exception {
        probe("springfielderror-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonSpringStringTrimmerWriterVetoesOnJbr(final int version) throws Exception {
        probe("springtrimmer-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonSpringAdvisorChainFactoryWriterVetoesOnJbr(final int version) throws Exception {
        probe("springchainfactory-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void jacksonSpringTypedStringValueWriterVetoesOnJbr(final int version) throws Exception {
        probe("springtypedstring-" + version);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2-bean", "3-bean", "2-name", "3-name"})
    void jacksonSpringBeanReferenceWriterVetoesOnJbr(final String scenario) throws Exception {
        probe("springbeanreference-" + scenario);
    }

    private void probe(final String scenario) throws Exception {
        final Path log = directory.resolve("metadata.log");
        final Process process = new ProcessBuilder(System.getProperty("triumph.testJbrJava"),
            "-XX:+AllowEnhancedClassRedefinition", "-javaagent:" + System.getProperty("triumph.testAgentJar"),
            "-cp", System.getProperty("triumph.testClasspath"), getClass().getName(), directory.toString(), scenario)
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (final java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
            });
        } finally {
            process.destroyForcibly();
        }
    }

    public static void main(final String[] arguments) throws Exception {
        if (arguments[1].startsWith("springbeanreference-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.springBeanReferenceWriterProbe(
                Integer.parseInt(scenario[1]), scenario[2], false, true);
            return;
        }
        if (arguments[1].startsWith("springtypedstring-")) {
            JacksonEnhancedRedefinitionPolicyTest.springTypedStringValueWriterProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("springchainfactory-")) {
            JacksonEnhancedRedefinitionPolicyTest.springAdvisorChainFactoryWriterProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("springtrimmer-")) {
            JacksonEnhancedRedefinitionPolicyTest.springStringTrimmerWriterProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("springfielderror-")) {
            JacksonEnhancedRedefinitionPolicyTest.springFieldErrorWriterProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("springrequestevent-")) {
            JacksonEnhancedRedefinitionPolicyTest.springRequestHandledEventWriterProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("springmulticaster-")) {
            JacksonEnhancedRedefinitionPolicyTest.springMulticasterWriterProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("springwrapper-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.springRetainedStateWrapperProbe(
                Integer.parseInt(scenario[1]), scenario[2], true);
            return;
        }
        if (arguments[1].startsWith("reviewedholes-")) {
            JacksonEnhancedRedefinitionPolicyTest.reviewedStaleSuccessProbe(arguments[1].substring("reviewedholes-".length()), true);
            return;
        }
        if (arguments[1].startsWith("unverifiedconfiguration-")) {
            JacksonEnhancedRedefinitionPolicyTest.unverifiedConfigurationProbe(
                arguments[1].substring("unverifiedconfiguration-".length()), true);
            return;
        }
        if (arguments[1].startsWith("reviewedstate-")) {
            JacksonEnhancedRedefinitionPolicyTest.reviewedRetainedStateProbe(arguments[1].substring("reviewedstate-".length()), true);
            return;
        }
        if (arguments[1].startsWith("atomicownership-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.atomicReferenceOwnershipProbe(Integer.parseInt(scenario[1]), scenario[2], true);
            return;
        }
        if (arguments[1].startsWith("customaccessor-")) {
            JacksonEnhancedRedefinitionPolicyTest.customJsonValueAccessorProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("unknowntarget-")) {
            JacksonEnhancedRedefinitionPolicyTest.unknownTargetLayoutProbe(Integer.parseInt(arguments[1].split("-")[1]), true);
            return;
        }
        if (arguments[1].startsWith("ordinaryownership-")) {
            JacksonEnhancedRedefinitionPolicyTest.ordinaryOwnershipContainerProbe(
                arguments[1].substring("ordinaryownership-".length()), true);
            return;
        }
        if (arguments[1].startsWith("unwrappedlists-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.unwrappedHandlerListProbe(Integer.parseInt(scenario[1]), scenario[2], true);
            return;
        }
        if (arguments[1].startsWith("staleownership-")) {
            JacksonEnhancedRedefinitionPolicyTest.staleSuccessOwnershipProbe(arguments[1].substring("staleownership-".length()), true);
            return;
        }
        if (arguments[1].startsWith("staletransformer-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.staleSuccessNameTransformerProbe(Integer.parseInt(scenario[1]), scenario[2], true);
            return;
        }
        if (arguments[1].startsWith("staletypefactory-")) {
            JacksonEnhancedRedefinitionPolicyTest.staleSuccessTypeFactoryProbe(Integer.parseInt(arguments[1].substring("staletypefactory-".length())), true);
            return;
        }
        if (arguments[1].startsWith("erasedconverter-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.erasedConverterProbe(Integer.parseInt(scenario[1]), scenario[2], "writer", true);
            return;
        }
        if (arguments[1].startsWith("opaquerootname-")) {
            JacksonEnhancedRedefinitionPolicyTest.rootNameProbe(Integer.parseInt(arguments[1].substring("opaquerootname-".length())),
                "serialization", true);
            return;
        }
        if (arguments[1].startsWith("ignoralsseparator-")) {
            JacksonEnhancedRedefinitionPolicyTest.retainedIgnoralsAndRootSeparatorProbe(
                arguments[1].substring("ignoralsseparator-".length()), true);
            return;
        }
        if (arguments[1].startsWith("uncheckedcollaborator-")) {
            JacksonEnhancedRedefinitionPolicyTest.uncheckedCollaboratorProbe(
                arguments[1].substring("uncheckedcollaborator-".length()), true);
            return;
        }
        if (arguments[1].startsWith("formatsubtype-")) {
            JacksonEnhancedRedefinitionPolicyTest.retainedFormatOrSubtypeProbe(
                arguments[1].substring("formatsubtype-".length()), true);
            return;
        }
        if (arguments[1].startsWith("visibilityzone-")) {
            JacksonEnhancedRedefinitionPolicyTest.retainedVisibilityOrTimeZoneProbe(
                arguments[1].substring("visibilityzone-".length()), true);
            return;
        }
        if (arguments[1].startsWith("factoryextension-")) {
            JacksonEnhancedRedefinitionPolicyTest.retainedFactoryExtensionProbe(
                arguments[1].substring("factoryextension-".length()), true);
            return;
        }
        if (arguments[1].startsWith("setterwriter-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.setterWriterProbe(Integer.parseInt(scenario[2]), scenario[1].equals("default"), true);
            return;
        }
        if (arguments[1].equals("converterwriter")) {
            JacksonEnhancedRedefinitionPolicyTest.converterWriterProbe(true, true);
            return;
        }
        if (arguments[1].startsWith("policyextension-")) {
            JacksonEnhancedRedefinitionPolicyTest.retainedPolicyExtensionProbe(
                arguments[1].substring("policyextension-".length()), true);
            return;
        }
        if (arguments[1].startsWith("opaqueserialization-")) {
            JacksonEnhancedRedefinitionPolicyTest.opaqueRetainedSerializationProbe(
                arguments[1].substring("opaqueserialization-".length()), true);
            return;
        }
        if (arguments[1].startsWith("retainedconverter-")) {
            JacksonEnhancedRedefinitionPolicyTest.moduleConverterRetainingWriterProbe(
                arguments[1].substring("retainedconverter-".length()), true);
            return;
        }
        if (arguments[1].startsWith("retainedcollaborator-")) {
            JacksonEnhancedRedefinitionPolicyTest.retainedMapperOrIdentityGeneratorProbe(
                arguments[1].substring("retainedcollaborator-".length()), true);
            return;
        }
        if (arguments[1].startsWith("roundtwentytwo-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundTwentyTwoProbe(arguments[1].substring("roundtwentytwo-".length()), true);
            return;
        }
        if (arguments[1].startsWith("roundtwentyone-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundTwentyOneProbe(arguments[1].substring("roundtwentyone-".length()), true);
            return;
        }
        if (arguments[1].startsWith("roundtwenty-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundTwentyNamingProbe(Integer.parseInt(arguments[1].substring("roundtwenty-".length())), true);
            return;
        }
        if (arguments[1].startsWith("roundnineteen-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundNineteenProbe(arguments[1].substring("roundnineteen-".length()), true);
            return;
        }
        if (arguments[1].startsWith("roundeighteen-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundEighteenProbe(arguments[1].substring("roundeighteen-".length()), true);
            return;
        }
        if (arguments[1].startsWith("roundseventeen-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundSeventeenProbe(arguments[1].substring("roundseventeen-".length()), true);
            return;
        }
        if (arguments[1].startsWith("roundsixteen-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundSixteenProbe(arguments[1].split("-")[1], true);
            return;
        }
        if (arguments[1].equals("roundfifteen")) {
            JacksonEnhancedRedefinitionPolicyTest.roundFifteenProbe(true);
            return;
        }
        if (arguments[1].startsWith("roundfourteen-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundFourteenProbe(Integer.parseInt(arguments[1].split("-")[1]), false, true);
            return;
        }
        if (arguments[1].startsWith("roundthirteen-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundThirteenProbe(Integer.parseInt(arguments[1].split("-")[1]), false, true);
            return;
        }
        if (arguments[1].startsWith("roundtwelve-")) {
            JacksonEnhancedRedefinitionPolicyTest.roundTwelveProbe(Integer.parseInt(arguments[1].split("-")[1]), false, true);
            return;
        }
        if (arguments[1].equals("roundeleven")) {
            JacksonEnhancedRedefinitionPolicyTest.roundElevenProbe(true);
            return;
        }
        if (arguments[1].startsWith("roundnine-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.roundNineProbe(Integer.parseInt(scenario[1]), Boolean.parseBoolean(scenario[2]));
            return;
        }
        if (arguments[1].startsWith("roundfive-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.roundFiveProbe(Path.of(arguments[0]), Integer.parseInt(scenario[2]), scenario[1]);
            return;
        }
        if (arguments[1].startsWith("roundfour-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.roundFourProbe(Integer.parseInt(scenario[2]), scenario[1]);
            return;
        }
        if (arguments[1].startsWith("graph-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.propertyGraphProbe(Integer.parseInt(scenario[2]), scenario[1]);
            return;
        }
        if (arguments[1].startsWith("jackson-")) {
            final String[] scenario = arguments[1].split("-");
            JacksonEnhancedRedefinitionPolicyTest.reload(Path.of(arguments[0]), Integer.parseInt(scenario[2]), scenario[1]);
            return;
        }
        if (arguments[1].equals("stale-dependent")) {
            UnchangedDependentOutputTest.probe(Path.of(arguments[0]), true, true);
            return;
        }
        if (!arguments[1].equals("metadata")) {
            replacementProbe(Path.of(arguments[0]), arguments[1]);
            return;
        }
        final Path sources = Files.createDirectories(Path.of(arguments[0]).resolve("src"));
        final Path source = sources.resolve("Failed.java");
        final Path output = sources.resolveSibling("classes");
        final String initial = "public class Failed { public Object factory() { return new Object() {}; } }";
        Files.writeString(source, initial);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> host = Class.forName("Failed", true, loader);
            final Class<?> anonymous = host.getMethod("factory").invoke(host.getConstructor().newInstance()).getClass();
            final var method = anonymous.getEnclosingMethod();
            final var enclosing = anonymous.getEnclosingClass();
            final var nest = host.getNestMembers();
            final var retransforms = new java.util.concurrent.atomic.AtomicInteger();
            final ClassFileTransformer observer = new ClassFileTransformer() {
                @Override
                public byte[] transform(final ClassLoader definingLoader, final String name, final Class<?> type,
                    final java.security.ProtectionDomain domain, final byte[] bytes) {
                    if (type != null) { retransforms.incrementAndGet(); }
                    return null;
                }
            };
            final var service = com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow();
            service.addTransformer(observer, true);
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(sources), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {},
                changed -> RebuildOutcome.failure(Duration.ZERO, "intentional rejection"))) {
                Files.writeString(source, initial.replace("public class Failed {", "public class Failed { public int added;"));
                assertFalse(engine.reloadNow(List.of(source)).applied());
                assertEquals(0, retransforms.get());
                assertEquals(method, anonymous.getEnclosingMethod());
                assertEquals(enclosing, anonymous.getEnclosingClass());
                assertTrue(anonymous.isAnonymousClass());
                assertArrayEquals(nest, host.getNestMembers());
            } finally {
                service.removeTransformer(observer);
            }
        }
    }

    private static void replacementProbe(final Path directory, final String scenario) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path source = root.resolve("Outer.java");
        final Path output = directory.resolve("classes");
        final String initial = "public class Outer { public static int value() { return 1; } "
            + "public static class Inner " + (scenario.equals("inherited-companion") ? "extends Outer " : "")
            + "{ public void call(String before) {} } }";
        Files.writeString(source, initial);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-parameters", "-d", output.toString(), source.toString()));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> outer = Class.forName("Outer", true, loader);
            final Class<?> inner = Class.forName("Outer$Inner", true, loader);
            final byte[] foreignBytes = Files.readAllBytes(output.resolve("Outer.class"));
            final byte[] innerBytes = Files.readAllBytes(output.resolve("Outer$Inner.class"));
            final var service = com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow();
            final var submitted = new java.util.HashSet<Class<?>>();
            final var mutations = new java.util.concurrent.atomic.AtomicInteger();
            final var rebuilds = new java.util.concurrent.atomic.AtomicInteger();
            final ContextRebuildHandler rebuilder = changed -> {
                rebuilds.incrementAndGet();
                if (scenario.equals("foreign-rebuild-failed")) {
                    return RebuildOutcome.failure(Duration.ZERO, "injected rebuild failure");
                }
                try (var replacementLoader = new java.net.URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                    final Class<?> replacement = Class.forName("Outer", true, replacementLoader);
                    assertEquals(2, replacement.getMethod("value").invoke(null));
                } catch (final Exception failure) { throw new IllegalStateException(failure); }
                return RebuildOutcome.success(Duration.ZERO, "replacement verified");
            };
            final Runnable foreignMutation = () -> {
                final var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
                final Thread foreign = new Thread(() -> {
                    try {
                        final boolean companion = scenario.equals("foreign-companion-callback");
                        service.redefineClasses(new java.lang.instrument.ClassDefinition(
                            companion ? inner : outer, companion ? innerBytes : foreignBytes));
                    } catch (final Throwable problem) { failure.set(problem); }
                });
                foreign.start();
                try { foreign.join(); }
                catch (final InterruptedException problem) { throw new IllegalStateException(problem); }
                assertEquals(null, failure.get());
            };
            final EngineConfig config = new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader).withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(config, new com.triumphinteractive.reload.core.ReloadListener() {},
                scenario.startsWith("foreign-rebuild") ? java.util.Optional.of(rebuilder) : java.util.Optional.empty(),
                java.util.Optional.empty(), java.util.Optional.of(changed -> {
                    if (scenario.endsWith("callback")) { foreignMutation.run(); }
                    return PostRedefinitionOutcome.success(Duration.ZERO, "callback complete");
                }), () -> true,
                replacements -> {
                    mutations.incrementAndGet();
                    submitted.addAll(replacements.keySet());
                    try {
                        if (scenario.equals("foreign-before")) { foreignMutation.run(); }
                        service.redefineClasses(replacements.entrySet().stream()
                            .map(entry -> new java.lang.instrument.ClassDefinition(entry.getKey(), entry.getValue()))
                            .toArray(java.lang.instrument.ClassDefinition[]::new));
                        if (scenario.equals("foreign-commit") || scenario.startsWith("foreign-rebuild")) {
                            foreignMutation.run();
                        }
                        return com.triumphinteractive.reload.agent.RedefinitionResult.success(replacements.size(), Duration.ZERO);
                    } catch (final Exception failure) { throw new IllegalStateException(failure); }
                }, (name, target) -> java.util.Optional.ofNullable(switch (name) {
                    case "Outer" -> outer;
                    case "Outer$Inner" -> inner;
                    default -> null;
                }), ReloadEngine.defaultFileOperations())) {
                Files.writeString(source, initial.replace("return 1", "return 2")
                    .replace("String before", scenario.equals("parameters") ? "String after" : "String before"));
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                if (scenario.equals("inherited-companion")) {
                    assertTrue(outcome.applied(), outcome::detail);
                    assertEquals(com.triumphinteractive.reload.core.ReloadTier.IN_PLACE, outcome.tier(), outcome::detail);
                    assertEquals(2, outer.getMethod("value").invoke(null));
                    assertTrue(submitted.contains(inner), "JBR implicitly redefines subclasses with their parent");
                    assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(inner).isPresent());
                } else if (scenario.equals("parameters")) {
                    assertTrue(outcome.applied(), outcome::detail);
                    assertEquals(com.triumphinteractive.reload.core.ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
                    assertEquals(2, outer.getMethod("value").invoke(null));
                    assertTrue(submitted.contains(inner), "Parameter-only companion must be submitted");
                    assertEquals("after", inner.getMethod("call", String.class).getParameters()[0].getName());
                } else if (scenario.equals("foreign-rebuild")) {
                    assertTrue(outcome.applied(), outcome::detail);
                    assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, outcome.tier());
                    assertEquals(1, rebuilds.get());
                    assertEquals(1, mutations.get());
                    assertEquals(1, outer.getMethod("value").invoke(null));
                    assertFalse(java.util.Arrays.equals(foreignBytes, Files.readAllBytes(output.resolve("Outer.class"))));
                } else {
                    assertFalse(outcome.applied(), outcome::detail);
                    assertEquals(com.triumphinteractive.reload.core.ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
                    assertEquals(1, mutations.get(), "Must not roll back across a changed epoch");
                    assertEquals(scenario.equals("foreign-rebuild-failed") ? 1 : 0, rebuilds.get());
                    assertArrayEquals(foreignBytes, Files.readAllBytes(output.resolve("Outer.class")));
                    assertEquals(scenario.equals("foreign-before") || scenario.equals("foreign-companion-callback") ? 2 : 1,
                        outer.getMethod("value").invoke(null));
                    assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(
                        scenario.equals("foreign-companion-callback") ? inner : outer).isEmpty(),
                        "Foreign JVM success must invalidate outstanding owned commit");
                }
            }
        }
    }
}
