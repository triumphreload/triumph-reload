package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.sun.net.httpserver.HttpServer;

final class JacksonEnhancedRedefinitionPolicyTest {
    @TempDir Path directory;

    public static class Dto { public String value = "old"; }
    public static class Other { public String value = "other"; }
    public static class SharedDto { public String value = "shared"; }
    @org.springframework.stereotype.Component
    public static class IntrospectedComponent { public String value = "old"; }
    @org.springframework.stereotype.Component
    public static final class PrebuiltComponent { public String value = "old"; }
    public static final class NullProviderValue { public String value; }
    public static final class RetainingMapper2 extends com.fasterxml.jackson.databind.ObjectMapper implements Iterable<Object> {
        private static final long serialVersionUID = 1L;
        private final com.fasterxml.jackson.databind.ObjectWriter retained = super.writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        @Override public java.util.Iterator<Object> iterator() { throw new AssertionError("mapper iterator must not execute"); }
        @Override public String writeValueAsString(final Object value) throws com.fasterxml.jackson.core.JsonProcessingException {
            calls.incrementAndGet();
            return retained.writeValueAsString(value);
        }
    }
    @com.fasterxml.jackson.annotation.JsonIdentityInfo(generator = com.fasterxml.jackson.annotation.ObjectIdGenerators.IntSequenceGenerator.class,
        resolver = RetainingIdResolver.class, property = "@id")
    public static final class RetainedResolvedIdentityValue { public String value = "bean"; }
    public static final class RetainingIdResolver implements com.fasterxml.jackson.annotation.ObjectIdResolver {
        private final com.fasterxml.jackson.databind.ObjectWriter retained = new com.fasterxml.jackson.databind.ObjectMapper()
            .writerFor(PrebuiltComponent.class);
        @Override public void bindItem(final com.fasterxml.jackson.annotation.ObjectIdGenerator.IdKey key, final Object value) {
            throw new AssertionError("resolver must not execute");
        }
        @Override public Object resolveId(final com.fasterxml.jackson.annotation.ObjectIdGenerator.IdKey key) {
            throw new AssertionError("resolver must not execute");
        }
        @Override public com.fasterxml.jackson.annotation.ObjectIdResolver newForDeserialization(final Object context) {
            throw new AssertionError("resolver must not execute");
        }
        @Override public boolean canUseFor(final com.fasterxml.jackson.annotation.ObjectIdResolver other) {
            throw new AssertionError("resolver must not execute");
        }
    }
    public static final class VisibilityDecision { public int value = 1; public int selected = 2; }
    private static final class RetainedConfigurationWriter {
        private final Object writer;
        private final AtomicInteger calls = new AtomicInteger();
        RetainedConfigurationWriter(final int version) throws Exception {
            final Object mapper = mapper(version);
            writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        }
        boolean includesAdded() {
            calls.incrementAndGet();
            try { return json(writer, new PrebuiltComponent()).contains("\"added\""); }
            catch (final Exception failure) { throw new IllegalStateException(failure); }
        }
    }
    public static final class RetainingVisibility2 extends com.fasterxml.jackson.databind.introspect.VisibilityChecker.Std {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingVisibility2(final RetainedConfigurationWriter state) {
            super(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.PUBLIC_ONLY);
            this.state = state;
        }
        @Override public boolean isFieldVisible(final java.lang.reflect.Field field) {
            return !field.getName().equals("selected") || state.includesAdded();
        }
    }
    public static final class RetainingVisibility3 extends tools.jackson.databind.introspect.VisibilityChecker {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingVisibility3(final RetainedConfigurationWriter state) {
            super(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.PUBLIC_ONLY);
            this.state = state;
        }
        @Override public boolean isFieldVisible(final tools.jackson.databind.introspect.AnnotatedField field) {
            return !field.getName().equals("selected") || state.includesAdded();
        }
    }
    public static final class RetainingTimeZone extends java.util.TimeZone {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingTimeZone(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public int getOffset(final long date) { return state.includesAdded() ? 3600000 : 0; }
        @Override public int getOffset(final int era, final int year, final int month, final int day,
            final int dayOfWeek, final int milliseconds) { return getOffset(0L); }
        @Override public int getRawOffset() { return getOffset(0L); }
        @Override public void setRawOffset(final int offset) { throw new AssertionError("setRawOffset"); }
        @Override public boolean useDaylightTime() { state.calls.incrementAndGet(); return false; }
        @Override public boolean inDaylightTime(final java.util.Date date) { state.calls.incrementAndGet(); return false; }
        @Override public Object clone() { state.calls.incrementAndGet(); return this; }
        @Override public boolean equals(final Object other) { state.calls.incrementAndGet(); return this == other; }
        @Override public int hashCode() { state.calls.incrementAndGet(); return System.identityHashCode(this); }
        @Override public String getID() { state.calls.incrementAndGet(); return "retained"; }
    }
    @com.fasterxml.jackson.annotation.JsonTypeInfo(use = com.fasterxml.jackson.annotation.JsonTypeInfo.Id.NAME)
    public static final class SubtypeDecision { public int value = 1; }
    public static final class RetainingSubtypeResolver2 extends com.fasterxml.jackson.databind.jsontype.impl.StdSubtypeResolver {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingSubtypeResolver2(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public com.fasterxml.jackson.databind.jsontype.SubtypeResolver copy() {
            state.calls.incrementAndGet(); return this;
        }
        @Override public java.util.Collection<com.fasterxml.jackson.databind.jsontype.NamedType> collectAndResolveSubtypesByClass(
            final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config,
            final com.fasterxml.jackson.databind.introspect.AnnotatedClass type) {
            return List.of(new com.fasterxml.jackson.databind.jsontype.NamedType(SubtypeDecision.class,
                state.includesAdded() ? "new" : "old"));
        }
    }
    public static final class RetainingSubtypeResolver3 extends tools.jackson.databind.jsontype.impl.StdSubtypeResolver {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingSubtypeResolver3(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public tools.jackson.databind.jsontype.SubtypeResolver snapshot() {
            state.calls.incrementAndGet(); return this;
        }
        @Override public java.util.Collection<tools.jackson.databind.jsontype.NamedType> collectAndResolveSubtypesByClass(
            final tools.jackson.databind.cfg.MapperConfig<?> config,
            final tools.jackson.databind.introspect.AnnotatedClass type) {
            return List.of(new tools.jackson.databind.jsontype.NamedType(SubtypeDecision.class,
                state.includesAdded() ? "new" : "old"));
        }
    }
    public static final class RetainingDateFormat extends java.text.DateFormat {
        private static final long serialVersionUID = 1L;
        private final com.fasterxml.jackson.databind.ObjectWriter retained = new com.fasterxml.jackson.databind.ObjectMapper()
            .writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        @Override public Object clone() { calls.incrementAndGet(); return this; }
        @Override public StringBuffer format(final java.util.Date date, final StringBuffer output,
            final java.text.FieldPosition position) {
            calls.incrementAndGet();
            try { return output.append(retained.writeValueAsString(new PrebuiltComponent())); }
            catch (final com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalStateException(failure); }
        }
        @Override public java.util.Date parse(final String input, final java.text.ParsePosition position) {
            throw new AssertionError("date format must not execute");
        }
    }
    @com.fasterxml.jackson.annotation.JsonIdentityInfo(generator = RetainingIdGenerator.class, property = "@id")
    public static final class RetainedIdentityValue { public String value = "bean"; }
    public static final class RetainingIdGenerator extends com.fasterxml.jackson.annotation.ObjectIdGenerator<String> {
        private static final long serialVersionUID = 1L;
        private static final AtomicInteger CALLS = new AtomicInteger();
        private final transient Object retained = new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class);
        @Override public Class<?> getScope() { CALLS.incrementAndGet(); return Object.class; }
        @Override public boolean canUseFor(final com.fasterxml.jackson.annotation.ObjectIdGenerator<?> other) {
            CALLS.incrementAndGet(); return other.getClass() == getClass();
        }
        @Override public RetainingIdGenerator forScope(final Class<?> scope) { CALLS.incrementAndGet(); return this; }
        @Override public RetainingIdGenerator newForSerialization(final Object context) { CALLS.incrementAndGet(); return this; }
        @Override public IdKey key(final Object key) { throw new AssertionError("generator must not execute"); }
        @Override public String generateId(final Object value) { throw new AssertionError("generator must not execute"); }
    }
    public static final class InstantiatedComponent { public int value; }
    public static final class RegisteredKey {
        public String value;
        private RegisteredKey() { }
        public static RegisteredKey valueOf(final String input) {
            final var key = new RegisteredKey();
            key.value = "factory";
            return key;
        }
    }
    public static final class CachingClassIntrospector2 extends com.fasterxml.jackson.databind.introspect.BasicClassIntrospector {
        private static final long serialVersionUID = 1L;
        private final transient java.util.Map<com.fasterxml.jackson.databind.JavaType,
            com.fasterxml.jackson.databind.introspect.BasicBeanDescription> descriptions = new java.util.HashMap<>();
        @Override public com.fasterxml.jackson.databind.introspect.BasicBeanDescription forSerialization(
            final com.fasterxml.jackson.databind.SerializationConfig config, final com.fasterxml.jackson.databind.JavaType type,
            final com.fasterxml.jackson.databind.introspect.ClassIntrospector.MixInResolver resolver) {
            return descriptions.computeIfAbsent(type, key -> super.forSerialization(config, key, resolver));
        }
    }
    public static final class BuilderBean { public String value; }
    public static final class ConverterInput { public String value; }
    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(converter = Converter2.class)
    @tools.jackson.databind.annotation.JsonDeserialize(converter = Converter3.class)
    public static final class ConvertedValue { }
    public static final class Converter2 extends com.fasterxml.jackson.databind.util.StdConverter<ConverterInput, ConvertedValue> {
        @Override public ConvertedValue convert(final ConverterInput input) { return new ConvertedValue(); }
    }
    public static final class Converter3 extends tools.jackson.databind.util.StdConverter<ConverterInput, ConvertedValue> {
        @Override public ConvertedValue convert(final ConverterInput input) { return new ConvertedValue(); }
    }
    public static final class ContentConvertedValue {
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(contentConverter = ContentConverter2.class)
        @tools.jackson.databind.annotation.JsonDeserialize(contentConverter = ContentConverter3.class)
        public String[] values;
    }
    public static final class ContentConverter2 extends com.fasterxml.jackson.databind.util.StdConverter<ConverterInput, String> {
        @Override public String convert(final ConverterInput input) { return input.value; }
    }
    public static final class ContentConverter3 extends tools.jackson.databind.util.StdConverter<ConverterInput, String> {
        @Override public String convert(final ConverterInput input) { return input.value; }
    }
    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(converter = UnresolvedConverter2.class)
    @tools.jackson.databind.annotation.JsonDeserialize(converter = UnresolvedConverter3.class)
    public static final class UnresolvedConvertedValue { }
    public static final class UnresolvedConverter2<T> extends com.fasterxml.jackson.databind.util.StdConverter<T, UnresolvedConvertedValue> {
        @Override public UnresolvedConvertedValue convert(final T input) { return new UnresolvedConvertedValue(); }
    }
    public static final class UnresolvedConverter3<T> extends tools.jackson.databind.util.StdConverter<T, UnresolvedConvertedValue> {
        @Override public UnresolvedConvertedValue convert(final T input) { return new UnresolvedConvertedValue(); }
    }
    private static final AtomicReference<ConverterInput> CREATOR_INPUT = new AtomicReference<>();
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(converter = OutputConverter2.class)
    @tools.jackson.databind.annotation.JsonSerialize(converter = OutputConverter3.class)
    public static final class SerializedValue { }
    public static final class OutputConverter2 extends com.fasterxml.jackson.databind.util.StdConverter<SerializedValue, ConverterInput> {
        @Override public ConverterInput convert(final SerializedValue input) { return new ConverterInput(); }
    }
    public static final class OutputConverter3 extends tools.jackson.databind.util.StdConverter<SerializedValue, ConverterInput> {
        @Override public ConverterInput convert(final SerializedValue input) { return new ConverterInput(); }
    }
    public static final class ContentSerializedValue {
        @com.fasterxml.jackson.databind.annotation.JsonSerialize(contentConverter = ContentOutputConverter2.class)
        @tools.jackson.databind.annotation.JsonSerialize(contentConverter = ContentOutputConverter3.class)
        public String[] values = {"bound"};
    }
    public static final class ContentOutputConverter2 extends com.fasterxml.jackson.databind.util.StdConverter<String, ConverterInput> {
        @Override public ConverterInput convert(final String input) { return new ConverterInput(); }
    }
    public static final class ContentOutputConverter3 extends tools.jackson.databind.util.StdConverter<String, ConverterInput> {
        @Override public ConverterInput convert(final String input) { return new ConverterInput(); }
    }
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(converter = UnresolvedOutputConverter2.class)
    @tools.jackson.databind.annotation.JsonSerialize(converter = UnresolvedOutputConverter3.class)
    public static final class UnresolvedSerializedValue { }
    public static final class UnresolvedOutputConverter2<T> extends com.fasterxml.jackson.databind.util.StdConverter<UnresolvedSerializedValue, T> {
        @Override public T convert(final UnresolvedSerializedValue input) { return null; }
    }
    public static final class UnresolvedOutputConverter3<T> extends tools.jackson.databind.util.StdConverter<UnresolvedSerializedValue, T> {
        @Override public T convert(final UnresolvedSerializedValue input) { return null; }
    }
    public static final class ModuleValue { }
    public static final class ModuleWrapper { public ModuleValue bean = new ModuleValue(); }
    public static final class IdentityId { public String value = "id"; }
    @com.fasterxml.jackson.annotation.JsonIdentityInfo(generator = BeanIdGenerator.class, property = "@id")
    public static final class IdentityValue { public String value = "bean"; }
    private static final AtomicInteger ID_GENERATIONS = new AtomicInteger();
    public static final class BeanIdGenerator extends com.fasterxml.jackson.annotation.ObjectIdGenerator<IdentityId> {
        private static final long serialVersionUID = 1L;
        @Override public Class<?> getScope() { return Object.class; }
        @Override public boolean canUseFor(final com.fasterxml.jackson.annotation.ObjectIdGenerator<?> other) {
            return other.getClass() == getClass();
        }
        @Override public BeanIdGenerator forScope(final Class<?> scope) { return this; }
        @Override public BeanIdGenerator newForSerialization(final Object context) { return this; }
        @Override public IdKey key(final Object key) { return new IdKey(getClass(), getScope(), key); }
        @Override public IdentityId generateId(final Object value) {
            ID_GENERATIONS.incrementAndGet();
            return new IdentityId();
        }
    }
    private static final AtomicInteger MODULE_CONVERSIONS = new AtomicInteger();
    public static final class RetainingStringConverter2 extends com.fasterxml.jackson.databind.util.StdConverter<ModuleValue, String> {
        private final com.fasterxml.jackson.databind.ObjectWriter retained;
        RetainingStringConverter2(final boolean retaining) {
            retained = retaining ? new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class) : null;
        }
        @Override public String convert(final ModuleValue input) {
            MODULE_CONVERSIONS.incrementAndGet();
            if (retained == null) { return "scalar"; }
            try { return retained.writeValueAsString(new PrebuiltComponent()); }
            catch (final com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalStateException(failure); }
        }
    }
    public static final class RetainingStringConverter3 extends tools.jackson.databind.util.StdConverter<ModuleValue, String> {
        private final tools.jackson.databind.ObjectWriter retained;
        RetainingStringConverter3(final boolean retaining) {
            retained = retaining ? tools.jackson.databind.json.JsonMapper.builder().build().writerFor(PrebuiltComponent.class) : null;
        }
        @Override public String convert(final ModuleValue input) {
            MODULE_CONVERSIONS.incrementAndGet();
            return retained == null ? "scalar" : retained.writeValueAsString(new PrebuiltComponent());
        }
    }
    public static final class ModuleOutputConverter2 extends com.fasterxml.jackson.databind.util.StdConverter<ModuleValue, ConverterInput> {
        @Override public ConverterInput convert(final ModuleValue input) {
            MODULE_CONVERSIONS.incrementAndGet();
            return new ConverterInput();
        }
    }
    public static final class ModuleOutputConverter3 extends tools.jackson.databind.util.StdConverter<ModuleValue, ConverterInput> {
        @Override public ConverterInput convert(final ModuleValue input) {
            MODULE_CONVERSIONS.incrementAndGet();
            return new ConverterInput();
        }
    }
    public static final class CustomNamingValue {
        public void acceptBean(final ConverterInput bean) { CREATOR_INPUT.set(bean); }
    }
    private static final AtomicReference<BuilderBean> BUILDER_BEAN = new AtomicReference<>();
    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(builder = BuilderImpl.class)
    @tools.jackson.databind.annotation.JsonDeserialize(builder = BuilderImpl.class)
    public static final class BuilderValue { }
    public interface BuilderInputs {
        default BuilderImpl acceptBean(final BuilderBean bean) {
            BUILDER_BEAN.set(bean);
            return (BuilderImpl) this;
        }
    }
    @com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder(withPrefix = "accept")
    @tools.jackson.databind.annotation.JsonPOJOBuilder(withPrefix = "accept")
    public static final class BuilderImpl implements BuilderInputs {
        public BuilderValue build() { return new BuilderValue(); }
    }
    public static class Outer { public static class Nested { public String value = "nested"; } }
    public static class Base { public String inherited = "base"; }
    public static class Wrapper { public Base bean; }
    public static class GenericWrapper { public List<? extends Base[]> beans; }
    public static class GetterWrapper { public Base getBean() { return null; } }
    public static class SetterWrapper { public void setBean(final Base bean) { } }
    public static class AnnotatedAccessorWrapper {
        @com.fasterxml.jackson.annotation.JsonProperty("bean")
        public void accept(final Base bean) { }
    }
    public static class AnnotatedGenericWrapper {
        @com.fasterxml.jackson.annotation.JsonSetter("beans")
        public void accept(final List<Base> beans) { }
    }
    public static class AnnotatedGetterWrapper {
        @com.fasterxml.jackson.annotation.JsonGetter("bean")
        public Base reveal() { return null; }
    }
    public static class Jackson3AnnotatedWrapper {
        @tools.jackson.databind.annotation.JsonSerialize
        public Base reveal() { return null; }
    }
    public static class CreatorWrapper {
        @com.fasterxml.jackson.annotation.JsonCreator
        public CreatorWrapper(@com.fasterxml.jackson.annotation.JsonProperty("bean") final Base bean) { }
    }
    public static class FactoryWrapper {
        @com.fasterxml.jackson.annotation.JsonCreator
        public static FactoryWrapper create(@com.fasterxml.jackson.annotation.JsonProperty("bean") final Base bean) {
            return new FactoryWrapper();
        }
    }
    public static class ObjectWrapper { public Object bean = new Base(); }
    public static class UnboundedWrapper<T> { public T bean; }
    public static class InterfaceWrapper { public Contract bean; }
    public static class OverlappingBean extends Base implements Contract { }
    public static class OpenBean { public String value; }
    public static class OpenWrapper { public OpenBean bean; }
    public static class ContainerTypes {
        public java.util.HashMap<String, Object> object;
        public List<List<Object>> nested;
        @SuppressWarnings("rawtypes") public List<List> erased;
        public List<? extends String> wildcard;
    }
    public static class WildcardWrapper { public List<? extends String> beans; }
    public static final class BundledBean { public String value; }
    private static final AtomicReference<BundledBean> BUNDLED = new AtomicReference<>();
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @com.fasterxml.jackson.annotation.JacksonAnnotationsInside
    @com.fasterxml.jackson.annotation.JsonSetter("bean")
    public @interface SetterBundle { }
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @com.fasterxml.jackson.annotation.JacksonAnnotationsInside
    @SetterBundle
    public @interface NestedSetterBundle { }
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @com.fasterxml.jackson.annotation.JacksonAnnotationsInside
    @com.fasterxml.jackson.annotation.JsonProperty("bean")
    public @interface PropertyBundle { }
    public static class BundledSetterWrapper {
        @NestedSetterBundle public void accept(final BundledBean bean) { BUNDLED.set(bean); }
    }
    public static class BundledGetterWrapper {
        @PropertyBundle public BundledBean reveal() { return new BundledBean(); }
    }
    public static class BundledCreatorWrapper {
        @com.fasterxml.jackson.annotation.JsonCreator
        public BundledCreatorWrapper(@PropertyBundle final BundledBean bean) { BUNDLED.set(bean); }
    }
    public abstract static class AbstractBean { public String value; }
    public static class ConcreteBean extends AbstractBean { }
    public static class AbstractWrapper { public AbstractBean bean; }
    public static class MixInWrapper { public void accept(final Base bean) { } }
    public abstract static class WrapperMixIn {
        @com.fasterxml.jackson.annotation.JsonProperty("bean")
        public abstract void accept(Base bean);
    }
    public record RecordWrapper(Base bean) { }
    public static class RecursiveWrapper<T extends Base> { public RecursiveWrapper<T> next; public T bean; }
    @com.fasterxml.jackson.annotation.JsonTypeInfo(use = com.fasterxml.jackson.annotation.JsonTypeInfo.Id.CLASS)
    public static class Polymorphic { public String value; }
    public static class PolymorphicWrapper { public Polymorphic bean; }
    @com.fasterxml.jackson.annotation.JsonSubTypes(@com.fasterxml.jackson.annotation.JsonSubTypes.Type(Child.class))
    public static class Subtypes { public String value; }
    public static class Middle extends Base { }
    public static class Child extends Middle { public String value = "child"; }
    public interface Contract { default String getContract() { return "contract"; } }
    public interface Subcontract extends Contract { }
    public static class Implementation implements Subcontract { }
    public static class NestedChild extends Outer.Nested { }
    @SuppressWarnings("removal")
    public static class Opaque$ByteBuddy$Converter extends MappingJackson2HttpMessageConverter { }
    /** Raw FactoryBean so Spring cannot predict a product type without creating the bean. */
    @SuppressWarnings("rawtypes")
    public static final class RawNullTypeFactory implements FactoryBean {
        private final AtomicInteger creations;
        RawNullTypeFactory(final AtomicInteger creations) { this.creations = creations; }
        @Override public Object getObject() {
            creations.incrementAndGet();
            return new com.fasterxml.jackson.databind.ObjectMapper();
        }
        @Override public Class getObjectType() { return null; }
    }

    private static Object mapper(final int version) {
        return version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper()
            : tools.jackson.databind.json.JsonMapper.builder().build();
    }

    private static String json(final Object mapper, final Object value) throws Exception {
        return (String) mapper.getClass().getMethod("writeValueAsString", Object.class).invoke(mapper, value);
    }

    private static EnhancedRedefinitionRequest request(final Class<?> type) throws Exception {
        final byte[] bytes;
        try (var resource = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            bytes = java.util.Objects.requireNonNull(resource, "class resource").readAllBytes();
        }
        final var shape = ClassShapeReader.read(bytes);
        final Path source = Path.of(type.getSimpleName() + ".java");
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(source), List.of(
            new EnhancedRedefinitionRequest.ClassChange(type.getName(), source, true, Optional.of(type),
                shape, shape, ShapeComparator.compare(shape, shape))));
    }

    private static EnhancedRedefinitionPolicy guard(final GenericApplicationContext context) {
        return JacksonEnhancedRedefinitionPolicy.guard(context.getClassLoader(), () -> context, ignored -> true);
    }

    private static org.springframework.aop.target.LazyInitTargetSource lazySource(
        final GenericApplicationContext context, final String name) {
        final var source = new org.springframework.aop.target.LazyInitTargetSource();
        source.setTargetBeanName(name);
        source.setBeanFactory(context.getBeanFactory());
        return source;
    }

    private static Object advisedProxy(final org.springframework.aop.TargetSource source) {
        return springAdvisedProxy(source);
    }

    private static Object applicationAdvisedProxy(final org.springframework.aop.TargetSource source) {
        return java.lang.reflect.Proxy.newProxyInstance(JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader(),
            new Class<?>[] {org.springframework.aop.framework.Advised.class}, (proxy, method, arguments) -> {
                if (method.getName().equals("getTargetSource") && method.getParameterCount() == 0) {
                    return source;
                }
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "toString" -> "advised-proxy";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == arguments[0];
                        default -> throw new AssertionError(method.getName());
                    };
                }
                throw new AssertionError("Advised method invoked: " + method);
            });
    }

    private static java.lang.reflect.Field targetClassField() throws ReflectiveOperationException {
        final var field = org.springframework.aop.target.AbstractBeanFactoryBasedTargetSource.class
            .getDeclaredField("targetClass");
        field.setAccessible(true);
        return field;
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    @SuppressWarnings("unchecked")
    void retainedNullProviderWriterVetoesWithoutCallbacks(final int version, final boolean registered) throws Exception {
        final Object source = mapper(version);
        source.getClass().getMethod("readValue", String.class, Class.class)
            .invoke(source, "{\"value\":\"warm\"}", NullProviderValue.class);
        final Object root = ((java.util.Map<?, ?>) cacheField(source, "_rootDeserializers")).values().iterator().next();
        final AtomicInteger calls = new AtomicInteger();
        final Object mapper;
        final Object provider;
        if (version == 2) {
            final var retained = new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class);
            assertNotNull(cacheField(cacheField(retained, "_prefetch"), "valueSerializer"));
            final var nulls = new com.fasterxml.jackson.databind.deser.NullValueProvider() {
                @Override public Object getNullValue(final com.fasterxml.jackson.databind.DeserializationContext context) {
                    calls.incrementAndGet();
                    try { return retained.writeValueAsString(new PrebuiltComponent()); }
                    catch (final com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalStateException(failure); }
                }
                @Override public com.fasterxml.jackson.databind.util.AccessPattern getNullAccessPattern() {
                    calls.incrementAndGet(); return com.fasterxml.jackson.databind.util.AccessPattern.DYNAMIC;
                }
            };
            final var bean = assertInstanceOf(com.fasterxml.jackson.databind.deser.BeanDeserializer.class, root);
            final var property = bean.findProperty("value");
            bean.replaceProperty(property, property.withNullProvider(nulls));
            assertSame(nulls, bean.findProperty("value").getNullValueProvider());
            provider = nulls;
            mapper = registered ? com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(
                new com.fasterxml.jackson.databind.module.SimpleModule().addDeserializer(NullProviderValue.class,
                    (com.fasterxml.jackson.databind.JsonDeserializer<NullProviderValue>) root)).build() : source;
        } else {
            final var retained = tools.jackson.databind.json.JsonMapper.builder().build().writerFor(PrebuiltComponent.class);
            assertNotNull(cacheField(cacheField(retained, "_prefetch"), "valueSerializer"));
            final var nulls = new tools.jackson.databind.deser.NullValueProvider() {
                @Override public Object getNullValue(final tools.jackson.databind.DeserializationContext context) {
                    calls.incrementAndGet(); return retained.writeValueAsString(new PrebuiltComponent());
                }
                @Override public tools.jackson.databind.util.AccessPattern getNullAccessPattern() {
                    calls.incrementAndGet(); return tools.jackson.databind.util.AccessPattern.DYNAMIC;
                }
            };
            final var bean = assertInstanceOf(tools.jackson.databind.deser.bean.BeanDeserializer.class, root);
            final var property = bean.findProperty(new tools.jackson.databind.PropertyName("value"));
            final var replacement = property.withNullProvider(nulls);
            ((tools.jackson.databind.deser.bean.BeanPropertyMap) cacheField(bean, "_beanProperties"))
                .replace(property, replacement);
            final var indexed = (tools.jackson.databind.deser.SettableBeanProperty[]) cacheField(bean, "_propsByIndex");
            for (int index = 0; index < indexed.length; index++) {
                if (indexed[index] == property) { indexed[index] = replacement; }
            }
            assertSame(nulls, bean.findProperty(new tools.jackson.databind.PropertyName("value")).getNullValueProvider());
            provider = nulls;
            mapper = registered ? tools.jackson.databind.json.JsonMapper.builder().addModule(
                new tools.jackson.databind.module.SimpleModule().addDeserializer(NullProviderValue.class,
                    (tools.jackson.databind.ValueDeserializer<NullProviderValue>) root)).build() : source;
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertAll(
                () -> assertFalse(before, "null provider retains writer: pre-check"),
                () -> assertFalse(after, "null provider retains writer: post-check"),
                () -> assertEquals(0, calls.get(), "provider callbacks must not execute"),
                () -> assertSame(provider, cacheField(version == 2
                    ? ((com.fasterxml.jackson.databind.deser.BeanDeserializer) root).findProperty("value")
                    : ((tools.jackson.databind.deser.bean.BeanDeserializer) root)
                        .findProperty(new tools.jackson.databind.PropertyName("value")), "_nullProvider")));
        }
    }

    public static final class ScalarChainTarget implements ApplicationMapperFacade {
        private final String value = "scalar";
        @Override public String writeValueAsString(final Object input) {
            throw new AssertionError("proxy target must not execute: " + value);
        }
    }

    private static final class RetainingAdvisorChainFactory implements org.springframework.aop.framework.AdvisorChainFactory {
        private final Object writer;
        private final AtomicInteger calls;
        RetainingAdvisorChainFactory(final Object writer, final AtomicInteger calls) {
            this.writer = writer;
            this.calls = calls;
        }
        @Override public List<Object> getInterceptorsAndDynamicInterceptionAdvice(
            final org.springframework.aop.framework.Advised config, final java.lang.reflect.Method method,
            final Class<?> targetClass) {
            calls.incrementAndGet(); throw new AssertionError("advisor-chain factory must not execute");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void springAdvisorChainFactoryWriterVetoesWithoutCallbacks(final int version) throws Exception {
        springAdvisorChainFactoryWriterProbe(version, false);
    }

    static void springAdvisorChainFactoryWriterProbe(final int version, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "chain factory must retain a prefetched property table");
        final AtomicInteger calls = new AtomicInteger();
        final var factory = new RetainingAdvisorChainFactory(writer, calls);
        final var configuration = new org.springframework.aop.framework.ProxyFactory(new ScalarChainTarget());
        configuration.setAdvisorChainFactory(factory);
        final Object proxy = configuration.getProxy();
        assertTrue(((List<?>) cacheField(configuration, "advisors")).isEmpty(), "no advisor-list retention");
        assertSame(factory, cacheField(configuration, "advisorChainFactory"));
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyMapper", com.fasterxml.jackson.databind.ObjectMapper.class, () -> {
                calls.incrementAndGet(); throw new AssertionError("inspection must not create a mapper");
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("retainedProxy", proxy);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection callbacks");
            assertSame(writer, cacheField(factory, "writer"));
            assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()), "chain factory writer stays stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"),
                    "fresh mapper observes the actual getter addition");
            }
            assertAll(() -> assertFalse(before, "advisor-chain factory retains writer: pre-check"),
                () -> assertFalse(after, "advisor-chain factory retains writer: post-check"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"default", "stock", "subclass"})
    void springAdvisorChainFactoryRequiresExactEmptyStockState(final String kind) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final var configuration = new org.springframework.aop.framework.ProxyFactory(new ScalarChainTarget());
        if (kind.equals("stock")) {
            configuration.setAdvisorChainFactory(new org.springframework.aop.framework.DefaultAdvisorChainFactory());
        } else if (kind.equals("subclass")) {
            configuration.setAdvisorChainFactory(new org.springframework.aop.framework.DefaultAdvisorChainFactory() {
                private static final long serialVersionUID = 1L;
                @Override public List<Object> getInterceptorsAndDynamicInterceptionAdvice(
                    final org.springframework.aop.framework.Advised config, final java.lang.reflect.Method method,
                    final Class<?> targetClass) {
                    calls.incrementAndGet(); throw new AssertionError("custom chain factory must not execute");
                }
            });
        }
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("proxy", configuration.getProxy());
            final var change = getterRequest(addedGetterBytes());
            final boolean eligible = !kind.equals("subclass");
            assertAll(() -> assertEquals(eligible, guard(context).allows(change), kind + " pre-check"),
                () -> assertEquals(eligible, guard(context).allowsAfterRedefinition(change), kind + " post-check"),
                () -> assertEquals(0, calls.get(), "inspection callbacks"));
        }
    }

    @ParameterizedTest @CsvSource({"2,bean,false", "3,bean,false", "2,name,false", "3,name,false",
        "2,bean,true", "3,bean,true", "2,name,true", "3,name,true"})
    void springBeanReferenceSourceWriterVetoesWithoutCallbacks(final int version, final String kind,
        final boolean nested) throws Exception {
        springBeanReferenceWriterProbe(version, kind, nested, false);
    }

    static void springBeanReferenceWriterProbe(final int version, final String kind, final boolean nested,
        final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "reference source must retain a prefetched property table");
        final org.springframework.beans.factory.config.BeanReference metadata;
        if (kind.equals("bean")) {
            final var reference = new org.springframework.beans.factory.config.RuntimeBeanReference("lazyMapper");
            assertEquals(org.springframework.beans.factory.config.RuntimeBeanReference.class, reference.getClass());
            reference.setSource(writer);
            metadata = reference;
        } else {
            final var reference = new org.springframework.beans.factory.config.RuntimeBeanNameReference("lazyMapper");
            assertEquals(org.springframework.beans.factory.config.RuntimeBeanNameReference.class, reference.getClass());
            reference.setSource(writer);
            metadata = reference;
        }
        final AtomicInteger calls = new AtomicInteger();
        final byte[] changed = addedGetterBytes("new");
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyMapper", com.fasterxml.jackson.databind.ObjectMapper.class, () -> {
                calls.incrementAndGet(); throw new AssertionError("inspection must not resolve the reference");
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("retainedReference", nested ? new AtomicReference<>(metadata) : metadata);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection callbacks");
            final Object retained = cacheField(metadata, "source");
            assertSame(writer, retained, "read reference source without getSource()");
            assertSame(serializer, cacheField(cacheField(retained, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(retained, new PrebuiltComponent()), "reference source writer stays stale");
                final var verifier = new com.fasterxml.jackson.databind.ObjectMapper();
                assertEquals(verifier.readTree("{\"value\":\"old\",\"added\":\"new\"}"),
                    verifier.readTree(json(mapper(version), new PrebuiltComponent())),
                    "fresh mapper observes the actual getter addition");
            }
            assertAll(() -> assertFalse(before, kind + " reference source retains writer: pre-check"),
                () -> assertFalse(after, kind + " reference source retains writer: post-check"));
        }
    }

    @ParameterizedTest @CsvSource({"bean,false", "bean,true", "name,false", "name,true"})
    void springBeanReferenceSubclassesVetoWithoutAccessors(final String kind, final boolean nested) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final org.springframework.beans.factory.config.BeanReference metadata = kind.equals("bean")
            ? new org.springframework.beans.factory.config.RuntimeBeanReference("lazyMapper") {
                @Override public Object getSource() {
                    calls.incrementAndGet(); throw new AssertionError("reference source getter must not execute");
                }
                @Override public String getBeanName() {
                    calls.incrementAndGet(); throw new AssertionError("reference name getter must not execute");
                }
                @Override public Class<?> getBeanType() {
                    calls.incrementAndGet(); throw new AssertionError("reference type getter must not execute");
                }
                @Override public boolean isToParent() {
                    calls.incrementAndGet(); throw new AssertionError("reference parent getter must not execute");
                }
            } : new org.springframework.beans.factory.config.RuntimeBeanNameReference("lazyMapper") {
                @Override public Object getSource() {
                    calls.incrementAndGet(); throw new AssertionError("reference source getter must not execute");
                }
                @Override public String getBeanName() {
                    calls.incrementAndGet(); throw new AssertionError("reference name getter must not execute");
                }
            };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("reference", nested ? new AtomicReference<>(metadata) : metadata);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "reference subclass pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "reference subclass post-check"),
                () -> assertEquals(0, calls.get(), "inspection callbacks"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void springTypedStringValueSourceWriterVetoesWithoutCallbacks(final int version) throws Exception {
        springTypedStringValueWriterProbe(version, false);
    }

    static void springTypedStringValueWriterProbe(final int version, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "metadata source must retain a prefetched property table");
        final var metadata = new org.springframework.beans.factory.config.TypedStringValue("x");
        assertEquals(org.springframework.beans.factory.config.TypedStringValue.class, metadata.getClass());
        metadata.setSource(writer);
        final AtomicInteger calls = new AtomicInteger();
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyMapper", com.fasterxml.jackson.databind.ObjectMapper.class, () -> {
                calls.incrementAndGet(); throw new AssertionError("inspection must not create a mapper");
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("retainedMetadata", metadata);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection callbacks");
            final Object retained = cacheField(metadata, "source");
            assertSame(writer, retained, "read TypedStringValue.source without getSource()");
            assertSame(serializer, cacheField(cacheField(retained, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(retained, new PrebuiltComponent()), "metadata source writer stays stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"),
                    "fresh mapper observes the actual getter addition");
            }
            assertAll(() -> assertFalse(before, "TypedStringValue source retains writer: pre-check"),
                () -> assertFalse(after, "TypedStringValue source retains writer: post-check"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void springTypedStringValueSubclassesVetoWithoutAccessors(final boolean nested) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final var metadata = new org.springframework.beans.factory.config.TypedStringValue("x") {
            @Override public Object getSource() {
                calls.incrementAndGet(); throw new AssertionError("metadata source getter must not execute");
            }
            @Override public String getValue() {
                calls.incrementAndGet(); throw new AssertionError("metadata value getter must not execute");
            }
            @Override public Class<?> resolveTargetType(final ClassLoader loader) {
                calls.incrementAndGet(); throw new AssertionError("metadata conversion must not execute");
            }
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("metadata", nested ? new AtomicReference<>(metadata) : metadata);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "metadata subclass pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "metadata subclass post-check"),
                () -> assertEquals(0, calls.get(), "inspection callbacks"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void springStringTrimmerSourceWriterVetoesWithoutCallbacks(final int version) throws Exception {
        springStringTrimmerWriterProbe(version, false);
    }

    static void springStringTrimmerWriterProbe(final int version, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "editor source must retain a prefetched property table");
        final var editor = new org.springframework.beans.propertyeditors.StringTrimmerEditor(false);
        assertEquals(org.springframework.beans.propertyeditors.StringTrimmerEditor.class, editor.getClass());
        editor.setSource(writer);
        final AtomicInteger calls = new AtomicInteger();
        editor.addPropertyChangeListener(event -> {
            calls.incrementAndGet(); throw new AssertionError("editor listener must not execute");
        });
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyMapper", com.fasterxml.jackson.databind.ObjectMapper.class, () -> {
                calls.incrementAndGet(); throw new AssertionError("inspection must not create a mapper");
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("retainedEditor", editor);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection callbacks");
            final var instrumentation = com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineModule(java.beans.PropertyEditorSupport.class.getModule(), java.util.Set.of(),
                java.util.Map.of(), java.util.Map.of("java.beans", java.util.Set.of(
                    JacksonEnhancedRedefinitionPolicyTest.class.getModule())), java.util.Set.of(), java.util.Map.of());
            assertSame(writer, cacheField(editor, "source"), "read PropertyEditorSupport.source without getSource()");
            assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()), "editor writer stays stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"),
                    "fresh mapper observes the actual getter addition");
            }
            assertAll(() -> assertFalse(before, "PropertyEditorSupport source retains writer: pre-check"),
                () -> assertFalse(after, "PropertyEditorSupport source retains writer: post-check"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void springPropertyEditorSubclassesVetoWithoutMethods(final boolean nested) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final var editor = new org.springframework.beans.propertyeditors.StringTrimmerEditor(false) {
            @Override public Object getSource() {
                calls.incrementAndGet(); throw new AssertionError("editor source getter must not execute");
            }
            @Override public Object getValue() {
                calls.incrementAndGet(); throw new AssertionError("editor getter must not execute");
            }
            @Override public String getAsText() {
                calls.incrementAndGet(); throw new AssertionError("editor conversion must not execute");
            }
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("editor", nested ? new AtomicReference<>(editor) : editor);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "editor subclass pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "editor subclass post-check"),
                () -> assertEquals(0, calls.get(), "inspection callbacks"));
        }
    }

    @ParameterizedTest @CsvSource({"2,event", "3,event", "2,beanWrapper", "3,beanWrapper"})
    void springRetainedStateWrappersVetoBeforeAndAfterRedefinition(final int version, final String kind) throws Exception {
        springRetainedStateWrapperProbe(version, kind, false);
    }

    static void springRetainedStateWrapperProbe(final int version, final String kind, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must retain a prefetched property table");
        final Object wrapper = kind.equals("event")
            ? new org.springframework.context.PayloadApplicationEvent<>(new Object(), writer)
            : new org.springframework.beans.BeanWrapperImpl(writer);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("wrapper", wrapper);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertSame(writer, cacheField(wrapper, kind.equals("event") ? "payload" : "wrappedObject"));
            assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()), "retained writer stays stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"),
                    "fresh mapper observes the real getter addition");
            }
            assertAll(() -> assertFalse(before, "Spring " + kind + " retains writer: pre-check"),
                () -> assertFalse(after, "Spring " + kind + " retains writer: post-check"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void springRequestHandledEventSourceWriterVetoesWithoutCallbacks(final int version) throws Exception {
        springRequestHandledEventWriterProbe(version, false);
    }

    static void springRequestHandledEventWriterProbe(final int version, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "event source must retain a prefetched property table");
        final var event = new org.springframework.web.context.support.RequestHandledEvent(writer, null, null, 0L);
        assertEquals(org.springframework.web.context.support.RequestHandledEvent.class, event.getClass());
        final AtomicInteger calls = new AtomicInteger();
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyMapper", com.fasterxml.jackson.databind.ObjectMapper.class, () -> {
                calls.incrementAndGet();
                throw new AssertionError("inspection must not create a mapper");
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("retainedEvent", event);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection callbacks");
            final Object retained = cacheField(event, "source");
            assertSame(writer, retained, "read EventObject.source without getSource()");
            assertSame(serializer, cacheField(cacheField(retained, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(retained, new PrebuiltComponent()), "event source writer stays stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"),
                    "fresh mapper observes the actual getter addition");
            }
            assertAll(() -> assertFalse(before, "RequestHandledEvent source retains writer: pre-check"),
                () -> assertFalse(after, "RequestHandledEvent source retains writer: post-check"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void springFieldErrorSourceWriterVetoesWithoutCallbacks(final int version) throws Exception {
        springFieldErrorWriterProbe(version, false);
    }

    static void springFieldErrorWriterProbe(final int version, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "error source must retain a prefetched property table");
        final var error = new org.springframework.validation.FieldError("bean", "value", "invalid");
        error.wrap(writer);
        final AtomicInteger calls = new AtomicInteger();
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyMapper", com.fasterxml.jackson.databind.ObjectMapper.class, () -> {
                calls.incrementAndGet();
                throw new AssertionError("inspection must not create a mapper");
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("retainedError", error);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection callbacks");
            final Object retained = cacheField(error, "source");
            assertSame(writer, retained, "read inherited ObjectError.source without unwrap()");
            assertSame(serializer, cacheField(cacheField(retained, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(retained, new PrebuiltComponent()), "error source writer stays stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"),
                    "fresh mapper observes the actual getter addition");
            }
            assertAll(() -> assertFalse(before, "FieldError source retains writer: pre-check"),
                () -> assertFalse(after, "FieldError source retains writer: post-check"));
        }
    }

    @ParameterizedTest @CsvSource({"object,false", "object,true", "field,false", "field,true"})
    void springObjectErrorSubclassesVetoWithoutAccessors(final String kind, final boolean nested) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final org.springframework.validation.ObjectError error = kind.equals("object")
            ? new org.springframework.validation.ObjectError("bean", "invalid") {
                private static final long serialVersionUID = 1L;
                @Override public String getObjectName() {
                    calls.incrementAndGet(); throw new AssertionError("error accessor must not execute");
                }
                @Override public <T> T unwrap(final Class<T> type) {
                    calls.incrementAndGet(); throw new AssertionError("error unwrap must not execute");
                }
            } : new org.springframework.validation.FieldError("bean", "value", "invalid") {
                private static final long serialVersionUID = 1L;
                @Override public Object getRejectedValue() {
                    calls.incrementAndGet(); throw new AssertionError("error accessor must not execute");
                }
                @Override public <T> T unwrap(final Class<T> type) {
                    calls.incrementAndGet(); throw new AssertionError("error unwrap must not execute");
                }
            };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("error", nested ? new AtomicReference<>(error) : error);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "error subclass pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "error subclass post-check"),
                () -> assertEquals(0, calls.get(), "inspection callbacks"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void springRequestHandledEventSubclassVetoesWithoutGetters(final boolean nested) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final var event = new org.springframework.web.context.support.RequestHandledEvent("scalar", null, null, 0L) {
            private static final long serialVersionUID = 1L;
            @Override public Object getSource() {
                calls.incrementAndGet(); throw new AssertionError("event source getter must not execute");
            }
            @Override public String getDescription() {
                calls.incrementAndGet(); throw new AssertionError("event description getter must not execute");
            }
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("event", nested ? new AtomicReference<>(event) : event);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "event subclass pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "event subclass post-check"),
                () -> assertEquals(0, calls.get(), "inspection callbacks"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void springMulticasterRetainingWriterVetoesWithoutCallbacks(final int version) throws Exception {
        springMulticasterWriterProbe(version, false);
    }

    static void springMulticasterWriterProbe(final int version, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "listener must retain a prefetched property table");
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<String> output = new AtomicReference<>();
        final var listener = new org.springframework.context.event.GenericApplicationListener() {
            @Override public boolean supportsEventType(final org.springframework.core.ResolvableType type) {
                throw new AssertionError("listener event-type callback must not execute");
            }
            @Override public boolean supportsSourceType(final Class<?> type) {
                throw new AssertionError("listener source-type callback must not execute");
            }
            @Override public int getOrder() { throw new AssertionError("listener order callback must not execute"); }
            @Override public boolean supportsAsyncExecution() { throw new AssertionError("listener async callback must not execute"); }
            @Override public void onApplicationEvent(final org.springframework.context.ApplicationEvent event) {
                calls.incrementAndGet();
                try { output.set(json(writer, new PrebuiltComponent())); }
                catch (final Exception failure) { throw new IllegalStateException(failure); }
            }
        };
        final var multicaster = new org.springframework.context.event.SimpleApplicationEventMulticaster();
        final Object retriever = cacheField(multicaster, "defaultRetriever");
        final Object listeners = new java.util.LinkedHashSet<>(List.of(listener));
        setCacheField(retriever, "applicationListeners", listeners);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "empty-context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty-context post-check"));
            context.getBeanFactory().registerSingleton("retainedMulticaster", multicaster);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "policy inspection must not execute the listener");
            assertSame(listeners, cacheField(retriever, "applicationListeners"));
            assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                // Deliberately bypass the veto, invoking only the retained listener after inspection.
                listener.onApplicationEvent(new org.springframework.context.event.ContextRefreshedEvent(context));
                assertEquals(1, calls.get());
                assertEquals("{\"value\":\"old\"}", output.get(), "listener-owned writer stays stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"),
                    "fresh mapper observes the actual getter addition");
            }
            assertAll(() -> assertFalse(before, "multicaster listener retains writer: pre-check"),
                () -> assertFalse(after, "multicaster listener retains writer: post-check"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"stock", "executor", "errorHandler", "listenerNames", "cachedListener",
        "unknownListeners", "foreignFactory", "foreignLoader", "wrappedListener"})
    void springMulticasterRetainedStateIsReadOnlyAndFailClosed(final String kind) throws Exception {
        final var calls = new AtomicInteger();
        final Object writer = new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class);
        final org.springframework.context.ApplicationListener<org.springframework.context.ApplicationEvent> listener = event -> {
            calls.incrementAndGet();
            throw new AssertionError("listener must not execute: " + writer.getClass().getName());
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final Object multicaster = kind.equals("cachedListener")
                ? context.getBeanFactory().getSingleton("applicationEventMulticaster")
                : new org.springframework.context.event.SimpleApplicationEventMulticaster(context.getBeanFactory());
            final Object retriever = cacheField(multicaster, "defaultRetriever");
            switch (kind) {
                case "stock" -> { }
                case "executor" -> setCacheField(multicaster, "taskExecutor", (java.util.concurrent.Executor) task -> {
                    calls.incrementAndGet(); throw new AssertionError("executor must not execute");
                });
                case "errorHandler" -> setCacheField(multicaster, "errorHandler", (org.springframework.util.ErrorHandler) error -> {
                    calls.incrementAndGet(); throw new AssertionError("error handler must not execute");
                });
                case "listenerNames" -> setCacheField(retriever, "applicationListenerBeans", new java.util.LinkedHashSet<>(List.of("uncreatedListener")));
                case "cachedListener" -> {
                    final var cache = (java.util.Map<?, ?>) cacheField(multicaster, "retrieverCache");
                    assertFalse(cache.isEmpty(), "refresh must populate the listener cache");
                    final Object cached = cache.values().iterator().next();
                    setCacheField(cached, "applicationListeners", new java.util.LinkedHashSet<>(List.of(listener)));
                    assertTrue(((java.util.Set<?>) cacheField(retriever, "applicationListeners")).isEmpty());
                }
                case "unknownListeners" -> setCacheField(retriever, "applicationListeners", new java.util.LinkedHashSet<>() {
                    private static final long serialVersionUID = 1L;
                    @Override public boolean isEmpty() { throw new AssertionError("set accessor must not execute"); }
                    @Override public java.util.Iterator<Object> iterator() { throw new AssertionError("set iterator must not execute"); }
                });
                case "foreignFactory" -> setCacheField(multicaster, "beanFactory", new org.springframework.beans.factory.support.DefaultListableBeanFactory());
                case "foreignLoader" -> setCacheField(multicaster, "beanClassLoader", new ClassLoader() { });
                case "wrappedListener" -> setCacheField(retriever, "applicationListeners", new java.util.LinkedHashSet<>(List.of(
                    new org.springframework.context.event.GenericApplicationListenerAdapter(listener))));
                default -> throw new IllegalArgumentException(kind);
            }
            if (!kind.equals("cachedListener")) { context.getBeanFactory().registerSingleton("retainedMulticaster", multicaster); }
            final var change = getterRequest(addedGetterBytes());
            final boolean eligible = kind.equals("stock");
            assertAll(() -> assertEquals(eligible, guard(context).allows(change), kind + " pre-check"),
                () -> assertEquals(eligible, guard(context).allowsAfterRedefinition(change), kind + " post-check"),
                () -> assertEquals(0, calls.get(), "inspection callbacks"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void springMulticasterSubclassVetoesWithoutGetters(final boolean nested) throws Exception {
        final var multicaster = new org.springframework.context.event.SimpleApplicationEventMulticaster() {
            @Override protected java.util.concurrent.Executor getTaskExecutor() {
                throw new AssertionError("executor getter must not execute");
            }
            @Override protected org.springframework.util.ErrorHandler getErrorHandler() {
                throw new AssertionError("error-handler getter must not execute");
            }
            @Override protected java.util.Collection<org.springframework.context.ApplicationListener<?>> getApplicationListeners() {
                throw new AssertionError("listener getter must not execute");
            }
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("multicaster", nested ? new AtomicReference<>(multicaster) : multicaster);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "multicaster subclass pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "multicaster subclass post-check"));
        }
    }

    @ParameterizedTest @CsvSource({"event,false", "event,true", "beanWrapper,false", "beanWrapper,true"})
    void springRetainedStateWrapperSubclassesVetoWithoutGetters(final String kind, final boolean nested) throws Exception {
        final Object wrapper = kind.equals("event")
            ? new org.springframework.context.PayloadApplicationEvent<String>("source", "scalar") {
                private static final long serialVersionUID = 1L;
                @Override public String getPayload() { throw new AssertionError("event payload getter must not execute"); }
            }
            : new org.springframework.beans.BeanWrapperImpl() { };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("wrapper", nested ? new AtomicReference<>(wrapper) : wrapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "wrapper subclass pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "wrapper subclass post-check"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"plain", "converter3", "adapter"})
    void defaultMvcJacksonMixInKeepsUnrelatedStructuralEditEligible(final String holder) throws Exception {
        try (var context = new GenericApplicationContext()) {
            if (holder.equals("adapter")) {
                context.registerBean("adapter", RequestMappingHandlerAdapter.class);
            } else {
                final Object bean = switch (holder) {
                    case "plain" -> mapper(3);
                    case "converter3" -> new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter();
                    default -> throw new IllegalArgumentException(holder);
                };
                context.getBeanFactory().registerSingleton("holder", bean);
            }
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertAll(() -> assertTrue(before, "default MVC pre-check: " + holder),
                () -> assertTrue(after, "default MVC post-check: " + holder));
        }
    }

    @Test
    @SuppressWarnings("removal")
    void uncustomizedJackson2MvcConverterKeepsStructuralEditEligible() throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new MappingJackson2HttpMessageConverter());
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertAll(() -> assertTrue(before, "stock MVC converter pre-check"),
                () -> assertTrue(after, "stock MVC converter post-check"));
        }
    }

    private static final class CodecHoldingConverter extends org.springframework.http.converter.AbstractHttpMessageConverter<Object> {
        private final Object retained;
        CodecHoldingConverter(final Object retained) { this.retained = retained; }
        @Override protected boolean supports(final Class<?> type) { throw new AssertionError("converter callback"); }
        @Override protected Object readInternal(final Class<?> type, final org.springframework.http.HttpInputMessage input) {
            throw new AssertionError("converter callback");
        }
        @Override protected void writeInternal(final Object value, final org.springframework.http.HttpOutputMessage output) {
            throw new AssertionError("converter callback: " + retained.getClass());
        }
    }

    public static final class FunctionalRequest {
        public String value;
        FunctionalRequest(final String value) { this.value = value; }
    }

    public static final class NativeConstructorRequest {
        public String value;
        @com.fasterxml.jackson.annotation.JsonCreator
        public NativeConstructorRequest(final String input) { throw new AssertionError("creator must not execute"); }
    }

    public static final class NativeMethodRequest {
        public String value;
        @com.fasterxml.jackson.annotation.JsonCreator
        public static NativeMethodRequest create(final String input) { throw new AssertionError("creator must not execute"); }
    }

    @ParameterizedTest @CsvSource({"2,constructor", "3,constructor", "2,method", "3,method"})
    void exactNativeInstantiatorCreatorsRemainEligibleWithoutInvocation(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final Class<?> requestType = kind.equals("constructor") ? NativeConstructorRequest.class : NativeMethodRequest.class;
        final Object reader = mapper.getClass().getMethod("readerFor", Class.class).invoke(mapper, requestType);
        final Object instantiator = cacheField(cacheField(reader, "_rootDeserializer"), "_valueInstantiator");
        final Object creator = cacheField(instantiator, "_fromStringCreator");
        assertEquals((version == 2 ? "com.fasterxml.jackson" : "tools.jackson") + ".databind.introspect.Annotated"
            + (kind.equals("constructor") ? "Constructor" : "Method"), creator.getClass().getName());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    private static final class WriterRetainingCreator extends com.fasterxml.jackson.databind.introspect.AnnotatedWithParams {
        private static final long serialVersionUID = 1L;
        private final com.fasterxml.jackson.databind.ObjectWriter retained;
        private final AtomicInteger calls = new AtomicInteger();
        WriterRetainingCreator(final com.fasterxml.jackson.databind.ObjectWriter retained) {
            super(null, new com.fasterxml.jackson.databind.introspect.AnnotationMap(), null);
            this.retained = retained;
        }
        @Override public Object call1(final Object input) throws Exception {
            calls.incrementAndGet();
            return new FunctionalRequest(retained.writeValueAsString(new PrebuiltComponent()));
        }
        @Override public Object call() { throw new AssertionError("creator callback"); }
        @Override public Object call(final Object[] arguments) { throw new AssertionError("creator callback"); }
        @Override public int getParameterCount() { return 1; }
        @Override public Class<?> getRawParameterType(final int index) { return String.class; }
        @Override public com.fasterxml.jackson.databind.JavaType getParameterType(final int index) {
            return com.fasterxml.jackson.databind.type.TypeFactory.defaultInstance().constructType(String.class);
        }
        @Override @SuppressWarnings("deprecation")
        public java.lang.reflect.Type getGenericParameterType(final int index) { return String.class; }
        @Override public com.fasterxml.jackson.databind.introspect.Annotated withAnnotations(
            final com.fasterxml.jackson.databind.introspect.AnnotationMap annotations) { return this; }
        @Override public Class<?> getDeclaringClass() { return FunctionalRequest.class; }
        @Override public java.lang.reflect.Member getMember() { throw new AssertionError("creator metadata callback"); }
        @Override public java.lang.reflect.AnnotatedElement getAnnotated() { throw new AssertionError("creator metadata callback"); }
        @Override public int getModifiers() { return java.lang.reflect.Modifier.PUBLIC; }
        @Override public String getName() { return "retainingCreator"; }
        @Override public com.fasterxml.jackson.databind.JavaType getType() {
            return com.fasterxml.jackson.databind.type.TypeFactory.defaultInstance().constructType(FunctionalRequest.class);
        }
        @Override public Class<?> getRawType() { return FunctionalRequest.class; }
        @Override public void setValue(final Object bean, final Object value) { throw new AssertionError("creator callback"); }
        @Override public Object getValue(final Object bean) { throw new AssertionError("creator callback"); }
        @Override public boolean equals(final Object other) { return this == other; }
        @Override public int hashCode() { return System.identityHashCode(this); }
        @Override public String toString() { return "retainingCreator"; }
    }

    @ParameterizedTest @ValueSource(strings = {"creator-2", "converter-2", "converter-3"})
    void directConverterCallbacksRetainingWriterVetoWithoutInvocation(final String kind) throws Exception {
        final int version = kind.endsWith("2") ? 2 : 3;
        final Object callback = kind.startsWith("creator")
            ? new WriterRetainingCreator(new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class))
            : version == 2 ? new RetainingStringConverter2(true) : new RetainingStringConverter3(true);
        final Object writer = cacheField(callback, "retained");
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must retain a prefetched property table");
        assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()));
        final int conversions = MODULE_CONVERSIONS.get();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper(version));
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(callback));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "direct converter callback retains writer: pre-check " + kind),
                () -> assertFalse(after, "direct converter callback retains writer: post-check " + kind),
                () -> assertEquals(conversions, MODULE_CONVERSIONS.get(), "inspection must not execute converters"),
                () -> assertEquals(0, kind.startsWith("creator") ? ((WriterRetainingCreator) callback).calls.get() : 0,
                    "inspection must not execute creators"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
        }
    }

    @ParameterizedTest @CsvSource({"2,constructor", "3,constructor", "2,method", "3,method"})
    void directConverterNativeCreatorsRemainEligibleWithoutInvocation(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final Class<?> requestType = kind.equals("constructor") ? NativeConstructorRequest.class : NativeMethodRequest.class;
        final Object reader = mapper.getClass().getMethod("readerFor", Class.class).invoke(mapper, requestType);
        final Object creator = cacheField(cacheField(cacheField(reader, "_rootDeserializer"), "_valueInstantiator"),
            "_fromStringCreator");
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(creator));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"_defaultCreator", "_withArgsCreator", "_delegateCreator",
        "_arrayDelegateCreator", "_fromStringCreator", "_fromIntCreator", "_fromLongCreator", "_fromBigIntegerCreator",
        "_fromDoubleCreator", "_fromBigDecimalCreator", "_fromBooleanCreator"})
    void customInstantiatorCreatorRetainingWriterVetoesWithoutInvocation(final String slot) throws Exception {
        final var source = new com.fasterxml.jackson.databind.ObjectMapper();
        final var writer = source.writerFor(PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final var creator = new WriterRetainingCreator(writer);
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final Object codec = cacheField(mapper.readerFor(FunctionalRequest.class), "_rootDeserializer");
        assertEquals(com.fasterxml.jackson.databind.deser.BeanDeserializer.class, codec.getClass());
        final var instantiator = (com.fasterxml.jackson.databind.deser.std.StdValueInstantiator)
            cacheField(codec, "_valueInstantiator");
        assertEquals(com.fasterxml.jackson.databind.deser.std.StdValueInstantiator.class, instantiator.getClass());
        if (slot.equals("_fromStringCreator")) { instantiator.configureFromStringCreator(creator); }
        else { setCacheField(instantiator, slot, creator); }
        source.clearCaches();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "instantiator creator retains writer: pre-check " + slot),
                () -> assertFalse(after, "instantiator creator retains writer: post-check " + slot),
                () -> assertEquals(0, creator.calls.get(), "inspection must not invoke creator"),
                () -> assertSame(creator, cacheField(instantiator, slot)),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(source, 2);
        }
    }

    @ParameterizedTest @CsvSource({"string,false", "string,true", "bi,false", "bi,true"})
    void functionalScalarCallbacksRetainingWriterVetoWithoutInvocation(final String kind, final boolean javaType) throws Exception {
        final var source = tools.jackson.databind.json.JsonMapper.builder().build();
        final var writer = source.writerFor(PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final var calls = new AtomicInteger();
        final java.util.function.Function<String, FunctionalRequest> stringFunction = input -> {
            calls.incrementAndGet();
            return new FunctionalRequest(writer.writeValueAsString(new PrebuiltComponent()));
        };
        final java.util.function.BiFunction<tools.jackson.core.JsonParser, tools.jackson.databind.DeserializationContext,
            FunctionalRequest> biFunction = (parser, context) -> {
                calls.incrementAndGet();
                return new FunctionalRequest(writer.writeValueAsString(new PrebuiltComponent()));
            };
        final var type = source.constructType(FunctionalRequest.class);
        final var codec = kind.equals("string") ? javaType
            ? new tools.jackson.databind.deser.std.FunctionalScalarDeserializer<>(type, stringFunction)
            : new tools.jackson.databind.deser.std.FunctionalScalarDeserializer<>(FunctionalRequest.class, stringFunction)
            : javaType ? new tools.jackson.databind.deser.std.FunctionalScalarDeserializer<>(type, biFunction)
                : new tools.jackson.databind.deser.std.FunctionalScalarDeserializer<>(FunctionalRequest.class, biFunction);
        final var mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(
            new tools.jackson.databind.module.SimpleModule().addDeserializer(FunctionalRequest.class, codec)).build();
        source.clearCaches();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "functional callback retains writer: pre-check"),
                () -> assertFalse(after, "functional callback retains writer: post-check"),
                () -> assertEquals(0, calls.get(), "functional callbacks must not execute"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(source, 3);
            assertEmptyMapperCaches(mapper, 3);
        }
    }

    private static Object independentDecorator(final int version, final String kind, final Object writer,
        final AtomicInteger calls) {
        if (kind.equals("generator")) {
            return version == 2 ? (com.fasterxml.jackson.core.util.JsonGeneratorDecorator) (factory, generator) -> {
                calls.incrementAndGet(); throw new AssertionError("decorator callback: " + writer.getClass());
            } : (tools.jackson.core.util.JsonGeneratorDecorator) (factory, generator) -> {
                calls.incrementAndGet(); throw new AssertionError("decorator callback: " + writer.getClass());
            };
        }
        if (kind.equals("input")) {
            return version == 2 ? new com.fasterxml.jackson.core.io.InputDecorator() {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public java.io.InputStream decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final java.io.InputStream input) { calls.incrementAndGet(); throw new AssertionError(retained.getClass()); }
                @Override public java.io.InputStream decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final byte[] input, final int offset, final int length) { throw new AssertionError("input callback"); }
                @Override public java.io.Reader decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final java.io.Reader input) { throw new AssertionError("input callback"); }
            } : new tools.jackson.core.io.InputDecorator() {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public java.io.InputStream decorate(final tools.jackson.core.io.IOContext context,
                    final java.io.InputStream input) { calls.incrementAndGet(); throw new AssertionError(retained.getClass()); }
                @Override public java.io.InputStream decorate(final tools.jackson.core.io.IOContext context,
                    final byte[] input, final int offset, final int length) { throw new AssertionError("input callback"); }
                @Override public java.io.Reader decorate(final tools.jackson.core.io.IOContext context,
                    final java.io.Reader input) { throw new AssertionError("input callback"); }
            };
        }
        return version == 2 ? new com.fasterxml.jackson.core.io.OutputDecorator() {
            private static final long serialVersionUID = 1L;
            private final transient Object retained = writer;
            @Override public java.io.OutputStream decorate(final com.fasterxml.jackson.core.io.IOContext context,
                final java.io.OutputStream output) { calls.incrementAndGet(); throw new AssertionError(retained.getClass()); }
            @Override public java.io.Writer decorate(final com.fasterxml.jackson.core.io.IOContext context,
                final java.io.Writer output) { throw new AssertionError("output callback"); }
        } : new tools.jackson.core.io.OutputDecorator() {
            private static final long serialVersionUID = 1L;
            private final transient Object retained = writer;
            @Override public java.io.OutputStream decorate(final tools.jackson.core.io.IOContext context,
                final java.io.OutputStream output) { calls.incrementAndGet(); throw new AssertionError(retained.getClass()); }
            @Override public java.io.Writer decorate(final tools.jackson.core.io.IOContext context,
                final java.io.Writer output) { throw new AssertionError("output callback"); }
        };
    }

    @ParameterizedTest @CsvSource({"2,input,bean", "3,input,bean", "2,output,bean", "3,output,bean",
        "2,generator,bean", "3,generator,bean", "2,input,converter", "3,input,converter",
        "2,output,converter", "3,output,converter", "2,generator,converter", "3,generator,converter",
        "2,input,optional", "3,input,optional", "2,output,optional", "3,output,optional",
        "2,generator,optional", "3,generator,optional"})
    void independentlyRetainedDecoratorsVetoWithoutInvocation(final int version, final String kind,
        final String owner) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final var calls = new AtomicInteger();
        final Object decorator = independentDecorator(version, kind, writer, calls);
        source.getClass().getMethod("clearCaches").invoke(source);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", owner.equals("bean") ? decorator
                : new CodecHoldingConverter(owner.equals("optional") ? Optional.of(decorator) : decorator));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "independent decorator pre-check: " + kind),
                () -> assertFalse(after, "independent decorator post-check: " + kind),
                () -> assertEquals(0, calls.get(), "decorators must not execute"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(source, version);
        }
    }

    public interface OptionalWriterFacade { Object writer(); }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void cachedLazyOptionalTargetVetoesAfterSingletonReplacementWithoutDispatch(final int version) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final Optional<Object> retained = Optional.of(writer);
        final var calls = new AtomicInteger();
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("target", retained);
            final var source = lazySource(context, "target");
            setCacheField(source, "target", retained);
            final var proxyFactory = new org.springframework.aop.framework.ProxyFactory();
            proxyFactory.setInterfaces(OptionalWriterFacade.class);
            proxyFactory.setTargetSource(source);
            proxyFactory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
                calls.incrementAndGet(); throw new AssertionError("proxy advice must not execute");
            });
            context.getBeanFactory().registerSingleton("facade", proxyFactory.getProxy());
            context.getDefaultListableBeanFactory().destroySingleton("target");
            context.getBeanFactory().registerSingleton("target", new Other());
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "cached lazy Optional target pre-check"),
                () -> assertFalse(after, "cached lazy Optional target post-check"),
                () -> assertEquals(0, calls.get(), "inspection must not dispatch proxy advice"),
                () -> assertSame(retained, cacheField(source, "target")),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(mapper, version);
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void advisedOptionalTargetVetoesWithoutUnwrapping(final int version, final boolean converter) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final Optional<Object> held = Optional.of(writer);
        final var calls = new AtomicInteger();
        final var factory = new org.springframework.aop.framework.ProxyFactory();
        factory.setInterfaces(OptionalWriterFacade.class);
        factory.setTargetSource(new org.springframework.aop.target.SingletonTargetSource(held));
        factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
            calls.incrementAndGet(); return held.orElseThrow();
        });
        final Object proxy = factory.getProxy();
        assertTrue(java.lang.reflect.Proxy.isProxyClass(proxy.getClass()));
        source.getClass().getMethod("clearCaches").invoke(source);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", converter ? new CodecHoldingConverter(proxy) : proxy);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "advised Optional target pre-check"),
                () -> assertFalse(after, "advised Optional target post-check"),
                () -> assertEquals(0, calls.get(), "proxy advice must not execute"),
                () -> assertSame(writer, held.orElseThrow()),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(source, version);
        }
    }

    @ParameterizedTest @CsvSource({"2,target", "3,target", "2,mixin", "3,mixin",
        "2,additional", "3,additional", "2,default", "3,default", "2,empty", "3,empty"})
    void standaloneModuleMixInsRequireExactProblemDetailPair(final int version, final String kind) throws Exception {
        final Class<?> target = kind.equals("target") ? PrebuiltComponent.class : org.springframework.http.ProblemDetail.class;
        final Class<?> mixIn = kind.equals("mixin") ? WrapperMixIn.class
            : org.springframework.http.converter.json.ProblemDetailJacksonMixin.class;
        final Object module;
        if (version == 2) {
            final var simple = new com.fasterxml.jackson.databind.module.SimpleModule();
            if (!kind.equals("empty")) { simple.setMixInAnnotation(target, mixIn); }
            if (kind.equals("additional")) { simple.setMixInAnnotation(PrebuiltComponent.class, WrapperMixIn.class); }
            module = simple;
        } else {
            final var simple = new tools.jackson.databind.module.SimpleModule();
            if (!kind.equals("empty")) { simple.setMixInAnnotation(target, mixIn); }
            if (kind.equals("additional")) { simple.setMixInAnnotation(PrebuiltComponent.class, WrapperMixIn.class); }
            module = simple;
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("module", module);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean eligible = kind.equals("default") || kind.equals("empty");
            assertAll(() -> assertEquals(eligible, guard(context).allows(change), "standalone mix-in pre-check: " + kind),
                () -> assertEquals(eligible, guard(context).allowsAfterRedefinition(change), "standalone mix-in post-check: " + kind));
        }
    }

    @ParameterizedTest @CsvSource({"writer,bean", "writer,converter", "writer,optional", "serializer,bean",
        "serializer,converter", "serializer,optional"})
    void independentJackson3FactoryRetainingCodecVetoesWithoutDecorating(final String kind, final String owner) throws Exception {
        final var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        final var writer = mapper.writerFor(PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final Object retained = kind.equals("writer") ? writer : serializer;
        final var calls = new AtomicInteger();
        final tools.jackson.core.util.JsonGeneratorDecorator decorator = (factory, generator) -> {
            calls.incrementAndGet();
            throw new AssertionError("decorator must not execute: " + retained.getClass());
        };
        final var factory = tools.jackson.core.json.JsonFactory.builder().addDecorator(decorator).build();
        mapper.clearCaches();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", owner.equals("bean") ? factory
                : new CodecHoldingConverter(owner.equals("optional") ? Optional.of(factory) : factory));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "independent Jackson 3 factory pre-check"),
                () -> assertFalse(after, "independent Jackson 3 factory post-check"),
                () -> assertEquals(0, calls.get(), "decorator must not execute"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(mapper, 3);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"bean", "converter", "optional"})
    void independentStockJackson3FactoryRemainsEligible(final String owner) throws Exception {
        final var factory = new tools.jackson.core.json.JsonFactory();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", owner.equals("bean") ? factory
                : new CodecHoldingConverter(owner.equals("optional") ? Optional.of(factory) : factory));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "stock factory pre-check"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "stock factory post-check"));
        }
    }

    @SuppressWarnings("deprecation")
    private static final class DirectRetainingFilter2 implements com.fasterxml.jackson.databind.ser.PropertyFilter {
        private final Object retained;
        DirectRetainingFilter2(final Object retained) { this.retained = retained; }
        @Override public void serializeAsField(final Object bean, final com.fasterxml.jackson.core.JsonGenerator generator,
            final com.fasterxml.jackson.databind.SerializerProvider provider, final com.fasterxml.jackson.databind.ser.PropertyWriter writer) {
            throw new AssertionError("filter must not execute: " + retained.getClass());
        }
        @Override public void serializeAsElement(final Object bean, final com.fasterxml.jackson.core.JsonGenerator generator,
            final com.fasterxml.jackson.databind.SerializerProvider provider, final com.fasterxml.jackson.databind.ser.PropertyWriter writer) {
            throw new AssertionError("filter must not execute");
        }
        @Override public void depositSchemaProperty(final com.fasterxml.jackson.databind.ser.PropertyWriter writer,
            final com.fasterxml.jackson.databind.node.ObjectNode node, final com.fasterxml.jackson.databind.SerializerProvider provider) {
            throw new AssertionError("filter must not execute");
        }
        @Override public void depositSchemaProperty(final com.fasterxml.jackson.databind.ser.PropertyWriter writer,
            final com.fasterxml.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor visitor,
            final com.fasterxml.jackson.databind.SerializerProvider provider) {
            throw new AssertionError("filter must not execute");
        }
    }

    private static final class DirectRetainingFilter3 implements tools.jackson.databind.ser.PropertyFilter {
        private final Object retained;
        DirectRetainingFilter3(final Object retained) { this.retained = retained; }
        @Override public tools.jackson.databind.ser.PropertyFilter snapshot() { throw new AssertionError("filter snapshot"); }
        @Override public void serializeAsProperty(final Object bean, final tools.jackson.core.JsonGenerator generator,
            final tools.jackson.databind.SerializationContext context, final tools.jackson.databind.ser.PropertyWriter writer) {
            throw new AssertionError("filter must not execute: " + retained.getClass());
        }
        @Override public void serializeAsElement(final Object bean, final tools.jackson.core.JsonGenerator generator,
            final tools.jackson.databind.SerializationContext context, final tools.jackson.databind.ser.PropertyWriter writer) {
            throw new AssertionError("filter must not execute");
        }
        @Override public void depositSchemaProperty(final tools.jackson.databind.ser.PropertyWriter writer,
            final tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor visitor,
            final tools.jackson.databind.SerializationContext context) {
            throw new AssertionError("filter must not execute");
        }
    }

    @ParameterizedTest @CsvSource({"2,bean", "3,bean", "2,converter", "3,converter", "2,optional", "3,optional",
        "2,configured", "3,configured"})
    void directPropertyFilterRetainingWriterVetoesWithoutCallbacks(final int version, final String owner) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final Object filter = version == 2 ? new DirectRetainingFilter2(writer) : new DirectRetainingFilter3(writer);
        final Object holder;
        if (owner.equals("configured")) {
            final Object provider = version == 2 ? new com.fasterxml.jackson.databind.ser.impl.SimpleFilterProvider()
                .addFilter("retained", (com.fasterxml.jackson.databind.ser.PropertyFilter) filter)
                : new tools.jackson.databind.ser.std.SimpleFilterProvider()
                    .addFilter("retained", (tools.jackson.databind.ser.PropertyFilter) filter);
            setCacheField(cacheField(mapper, "_serializationConfig"), "_filterProvider", provider);
            holder = mapper;
        } else {
            holder = owner.equals("bean") ? filter : new CodecHoldingConverter(owner.equals("optional") ? Optional.of(filter) : filter);
        }
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", holder);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "direct PropertyFilter retains writer pre-check"),
                () -> assertFalse(after, "direct PropertyFilter retains writer post-check"),
                () -> assertSame(writer, cacheField(filter, "retained")),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(mapper, version);
        }
    }

    @ParameterizedTest @CsvSource({"2,all", "3,all", "2,none", "3,none", "2,include", "3,include", "2,exclude", "3,exclude"})
    void independentStockPropertyFiltersRemainEligible(final int version, final String kind) throws Exception {
        final Object filter = version == 2 ? switch (kind) {
            case "all" -> com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter.serializeAll();
            case "none" -> com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter.filterOutAll();
            case "include" -> com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter.filterOutAllExcept("value");
            case "exclude" -> com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter.serializeAllExcept("value");
            default -> throw new IllegalArgumentException(kind);
        } : switch (kind) {
            case "all" -> tools.jackson.databind.ser.std.SimpleBeanPropertyFilter.serializeAll();
            case "none" -> tools.jackson.databind.ser.std.SimpleBeanPropertyFilter.filterOutAll();
            case "include" -> tools.jackson.databind.ser.std.SimpleBeanPropertyFilter.filterOutAllExcept("value");
            case "exclude" -> tools.jackson.databind.ser.std.SimpleBeanPropertyFilter.serializeAllExcept("value");
            default -> throw new IllegalArgumentException(kind);
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("filter", filter);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "stock filter pre-check"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "stock filter post-check"));
        }
    }

    @ParameterizedTest @CsvSource({"2,writer", "3,writer", "2,opaque", "3,opaque", "2,subclass", "3,subclass"})
    @SuppressWarnings("unchecked")
    void stockPropertyFilterWithUnprovenStateVetoesWithoutCallbacks(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final java.util.Set<String> properties;
        if (kind.equals("opaque")) {
            properties = new java.util.HashSet<>() {
                private static final long serialVersionUID = 1L;
                private final Object retained = writer;
                @Override public java.util.Iterator<String> iterator() { throw new AssertionError("set callback: " + retained.getClass()); }
                @Override public int size() { throw new AssertionError("set callback"); }
            };
        } else {
            final var retained = new java.util.HashSet<Object>();
            retained.add(writer);
            properties = (java.util.Set<String>) (java.util.Set<?>) retained;
        }
        final Object filter = kind.equals("subclass") ? version == 2
            ? new com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter.SerializeExceptFilter(java.util.Set.of()) {
                private static final long serialVersionUID = 1L;
                private final Object retained = writer;
            } : new tools.jackson.databind.ser.std.SimpleBeanPropertyFilter.SerializeExceptFilter(java.util.Set.of()) {
                private static final long serialVersionUID = 1L;
                private final Object retained = writer;
            } : version == 2
                ? new com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter.SerializeExceptFilter(properties)
                : new tools.jackson.databind.ser.std.SimpleBeanPropertyFilter.SerializeExceptFilter(properties);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("filter", filter);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "unproven stock-filter state pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "unproven stock-filter state post-check"));
        }
    }

    public static class WriterHoldingSerializer2 extends com.fasterxml.jackson.databind.JsonSerializer<Object> {
        private final Object writer;
        WriterHoldingSerializer2(final Object writer) { this.writer = writer; }
        @Override public void serialize(final Object bean, final com.fasterxml.jackson.core.JsonGenerator generator,
            final com.fasterxml.jackson.databind.SerializerProvider provider) {
            throw new AssertionError("serializer callback: " + writer.getClass());
        }
    }
    public static class WriterHoldingSerializer3 extends tools.jackson.databind.ValueSerializer<Object> {
        private final Object writer;
        WriterHoldingSerializer3(final Object writer) { this.writer = writer; }
        @Override public void serialize(final Object bean, final tools.jackson.core.JsonGenerator generator,
            final tools.jackson.databind.SerializationContext context) {
            throw new AssertionError("serializer callback: " + writer.getClass());
        }
    }
    public interface ApplicationMapperFacade { String writeValueAsString(Object value); }

    private static Object springAdvisedProxy(final org.springframework.aop.TargetSource source) {
        final var factory = new org.springframework.aop.framework.ProxyFactory();
        factory.setInterfaces(ApplicationMapperFacade.class);
        factory.setTargetSource(source);
        return factory.getProxy();
    }

    @ParameterizedTest @ValueSource(strings = {"writer", "serializer", "key", "application"})
    void converterRetainedAdvisedFacadeVetoesWithoutDispatch(final String kind) throws Exception {
        final var writer = new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class);
        final Object retained = switch (kind) {
            case "serializer", "application" -> new WriterHoldingSerializer2(writer);
            case "writer" -> writer;
            case "key" -> new com.fasterxml.jackson.databind.KeyDeserializer() {
                @Override public Object deserializeKey(final String value, final com.fasterxml.jackson.databind.DeserializationContext context) {
                    throw new AssertionError("key callback");
                }
            };
            default -> throw new IllegalArgumentException(kind);
        };
        final var source = new org.springframework.aop.target.SingletonTargetSource(retained);
        final Object proxy = kind.equals("application") ? applicationAdvisedProxy(source) : springAdvisedProxy(source);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(proxy));
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "converter advised facade pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "converter advised facade post-check"));
        }
    }

    @Test
    void advisedObjectArrayTargetVetoesWithoutUnwrapping() throws Exception {
        final var writer = new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class);
        final Object[] retained = {writer};
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("facade", springAdvisedProxy(
                new org.springframework.aop.target.SingletonTargetSource(retained)));
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "advised object-array pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "advised object-array post-check"),
                () -> assertSame(writer, retained[0]));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"handler", "implementation", "springHandlerCustomConfig"})
    void unknownAdvisedImplementationNeverDispatchesGetter(final String kind) throws Exception {
        final var calls = new AtomicInteger();
        final var source = new org.springframework.aop.target.SingletonTargetSource(new Other());
        final var custom = new org.springframework.aop.framework.AdvisedSupport() {
            private static final long serialVersionUID = 1L;
            @Override public org.springframework.aop.TargetSource getTargetSource() {
                calls.incrementAndGet(); return source;
            }
        };
        final Object holder;
        if (kind.equals("handler")) {
            holder = java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ApplicationMapperFacade.class, org.springframework.aop.framework.Advised.class},
                (proxy, method, arguments) -> {
                    calls.incrementAndGet();
                    if (method.getName().equals("getTargetSource")) { return source; }
                    throw new AssertionError("application handler: " + method);
                });
        } else if (kind.equals("implementation")) {
            holder = custom;
        } else {
            holder = springAdvisedProxy(source);
            setCacheField(java.lang.reflect.Proxy.getInvocationHandler(holder), "advised", custom);
        }
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("advised", holder);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertEquals(0, calls.get(), "Advised getter/handler must not execute"),
                () -> assertFalse(before, "unverified Advised pre-check"),
                () -> assertFalse(after, "unverified Advised post-check"));
        }
    }

    private static final class RetainingFactoryConfig extends com.fasterxml.jackson.databind.cfg.DeserializerFactoryConfig {
        private static final long serialVersionUID = 1L;
        private final com.fasterxml.jackson.databind.ObjectReader retained;
        private final AtomicInteger calls;
        RetainingFactoryConfig(final com.fasterxml.jackson.databind.ObjectReader retained, final AtomicInteger calls) {
            this.retained = retained;
            this.calls = calls;
        }
        @Override public Iterable<com.fasterxml.jackson.databind.deser.Deserializers> deserializers() {
            calls.incrementAndGet();
            try {
                final var registrations = new com.fasterxml.jackson.databind.module.SimpleDeserializers();
                @SuppressWarnings("unchecked")
                final var codec = (com.fasterxml.jackson.databind.JsonDeserializer<PrebuiltComponent>) cacheField(retained, "_rootDeserializer");
                registrations.addDeserializer(PrebuiltComponent.class, codec);
                return List.of(registrations);
            } catch (final Exception failure) { throw new IllegalStateException(failure); }
        }
    }

    private static final class RetainingDatatypeFeatures2 extends com.fasterxml.jackson.databind.cfg.DatatypeFeatures {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingDatatypeFeatures2(final RetainedConfigurationWriter state) { super(0, 0, 0, 0); this.state = state; }
        @Override public boolean isEnabled(final com.fasterxml.jackson.databind.cfg.DatatypeFeature feature) {
            return feature == com.fasterxml.jackson.databind.cfg.EnumFeature.WRITE_ENUMS_TO_LOWERCASE && state.includesAdded();
        }
    }

    private static final class RetainingDatatypeFeatures3 extends tools.jackson.databind.cfg.DatatypeFeatures {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingDatatypeFeatures3(final RetainedConfigurationWriter state) { super(0, 0, 0, 0, 0, 0); this.state = state; }
        @Override public boolean isEnabled(final tools.jackson.databind.cfg.DatatypeFeature feature) {
            return feature == tools.jackson.databind.cfg.EnumFeature.WRITE_ENUMS_TO_LOWERCASE && state.includesAdded();
        }
    }

    @ParameterizedTest @ValueSource(strings = {"factory", "datatype-2-serialization", "datatype-2-deserialization",
        "datatype-3-serialization", "datatype-3-deserialization"})
    void unverifiedFactoryConfigOrDatatypeFeaturesVetoWithoutCallbacks(final String scenario) throws Exception {
        unverifiedConfigurationProbe(scenario, false);
    }

    static void unverifiedConfigurationProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.contains("3") ? 3 : 2;
        final Object mapper = mapper(version);
        final var calls = new AtomicInteger();
        final Object retained;
        final RetainedConfigurationWriter state;
        if (scenario.equals("factory")) {
            state = null;
            final var reader = new com.fasterxml.jackson.databind.ObjectMapper().readerFor(PrebuiltComponent.class);
            retained = cacheField(reader, "_rootDeserializer");
            assertNotNull(retained);
            final var config = new RetainingFactoryConfig(reader, calls);
            assertEquals(0, ((Object[]) cacheField(config, "_additionalDeserializers")).length);
            final var factory = new com.fasterxml.jackson.databind.deser.BeanDeserializerFactory(config);
            setCacheField(mapper, "_deserializationContext", new com.fasterxml.jackson.databind.deser.DefaultDeserializationContext.Impl(factory));
        } else {
            state = new RetainedConfigurationWriter(version);
            retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
            assertNotNull(retained);
            final Object features = version == 2 ? new RetainingDatatypeFeatures2(state) : new RetainingDatatypeFeatures3(state);
            setCacheField(cacheField(mapper, scenario.endsWith("-deserialization") ? "_deserializationConfig" : "_serializationConfig"),
                "_datatypeFeatures", features);
        }
        final byte[] changed;
        if (scenario.equals("factory")) {
            try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
                + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
                final var input = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
                final var output = new org.objectweb.asm.ClassWriter(input, 0);
                input.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                    @Override public void visitEnd() {
                        super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                        super.visitEnd();
                    }
                }, 0);
                changed = output.toByteArray();
            }
        } else { changed = addedGetterBytes(); }
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("mapper", mapper);
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "factory registration callbacks must not execute during inspection");
            if (state != null) { assertEquals(0, state.calls.get(), "datatype features must not execute during inspection"); }
            assertEmptyMapperCaches(mapper, version);
            if (mutate) {
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
                if (state == null) {
                    final var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                        () -> mapper.getClass().getMethod("readValue", String.class, Class.class)
                            .invoke(mapper, "{\"value\":\"old\",\"added\":\"new\"}", PrebuiltComponent.class));
                    assertInstanceOf(com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException.class, failure.getCause());
                    final Object fresh = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue("{\"value\":\"old\",\"added\":\"new\"}", PrebuiltComponent.class);
                    assertEquals("new", PrebuiltComponent.class.getField("added").get(fresh));
                } else {
                    assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer"));
                    assertEquals("{\"value\":\"old\"}", json(state.writer, new PrebuiltComponent()));
                    if (scenario.endsWith("-serialization")) {
                        assertEquals("\"VALUE\"", json(mapper, RetainedEnum.VALUE));
                        final Object fresh = mapper(version);
                        final Object freshFeatures = version == 2 ? new RetainingDatatypeFeatures2(new RetainedConfigurationWriter(version))
                            : new RetainingDatatypeFeatures3(new RetainedConfigurationWriter(version));
                        setCacheField(cacheField(fresh, "_serializationConfig"), "_datatypeFeatures", freshFeatures);
                        assertEquals("\"value\"", json(fresh, RetainedEnum.VALUE));
                    }
                }
            }
            assertAll(() -> assertFalse(before, scenario + " unverified configuration pre-check"),
                () -> assertFalse(after, scenario + " unverified configuration post-check"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void exactStandardDatatypeFeaturesInBothConfigsStayEligible(final int version) throws Exception {
        final Object mapper = mapper(version);
        for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
            final Object features = version == 2 ? com.fasterxml.jackson.databind.cfg.DatatypeFeatures.defaultFeatures()
                .with(com.fasterxml.jackson.databind.cfg.EnumFeature.WRITE_ENUMS_TO_LOWERCASE)
                : tools.jackson.databind.cfg.DatatypeFeatures.defaultFeatures()
                    .with(tools.jackson.databind.cfg.EnumFeature.WRITE_ENUMS_TO_LOWERCASE);
            setCacheField(cacheField(mapper, config), "_datatypeFeatures", features);
        }
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("mapper", mapper);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void trustedSpringAdvisedMetadataKeepsUnrelatedTargetEligible(final boolean cglib) throws Exception {
        final var calls = new AtomicInteger();
        final var factory = new org.springframework.aop.framework.ProxyFactory(new Other());
        factory.setProxyTargetClass(cglib);
        if (!cglib) { factory.setInterfaces(ApplicationMapperFacade.class); }
        factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
            calls.incrementAndGet(); throw new AssertionError("proxy advice");
        });
        final Object proxy = factory.getProxy();
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("proxy", proxy);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)),
                () -> assertEquals(0, calls.get()));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"key-2", "key-3", "advised-2", "advised-3",
        "advisedTarget-2", "advisedTarget-3", "facade-2", "facade-3"})
    void reviewedRetainedStateVetoesWithoutCallbacks(final String scenario) throws Exception {
        reviewedRetainedStateProbe(scenario, false);
    }

    static void reviewedRetainedStateProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must retain a prefetched property table");
        final var callbacks = new AtomicInteger();
        final Object holder;
        if (scenario.startsWith("key")) {
            final Object key = version == 2 ? new com.fasterxml.jackson.databind.KeyDeserializer() {
                private final Object retained = writer;
                @Override public Object deserializeKey(final String value, final com.fasterxml.jackson.databind.DeserializationContext context) {
                    throw new AssertionError("key deserializer callback: " + retained.getClass());
                }
            } : new tools.jackson.databind.KeyDeserializer() {
                private final Object retained = writer;
                @Override public Object deserializeKey(final String value, final tools.jackson.databind.DeserializationContext context) {
                    throw new AssertionError("key deserializer callback: " + retained.getClass());
                }
            };
            holder = new CodecHoldingConverter(key);
        } else if (scenario.startsWith("advised")) {
            final Object codec = version == 2 ? new WriterHoldingSerializer2(writer) : new WriterHoldingSerializer3(writer);
            if (scenario.startsWith("advisedTarget")) {
                // This proxy's class has no Jackson base; only the passive target type identifies its codec state.
                holder = advisedProxy(new org.springframework.aop.target.SingletonTargetSource(codec));
            } else {
                final var factory = new org.springframework.aop.framework.ProxyFactory(codec);
                factory.setProxyTargetClass(true);
                factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
                    callbacks.incrementAndGet();
                    throw new AssertionError("serializer advice must not execute");
                });
                final Object proxy = factory.getProxy();
                assertTrue(proxy instanceof org.springframework.cglib.proxy.Factory);
                holder = new CodecHoldingConverter(proxy);
            }
        } else {
            final var unrelated = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
            unrelated.registerSingleton("unrelated", new Other());
            final var source = new org.springframework.aop.target.AbstractBeanFactoryBasedTargetSource() {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = mapper;
                @Override public Class<?> getTargetClass() { callbacks.incrementAndGet(); return retained.getClass(); }
                @Override public Object getTarget() { callbacks.incrementAndGet(); return retained; }
            };
            source.setTargetBeanName("unrelated");
            source.setBeanFactory(unrelated);
            holder = java.lang.reflect.Proxy.newProxyInstance(JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader(),
                new Class<?>[] {ApplicationMapperFacade.class, org.springframework.aop.framework.Advised.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getTargetSource")) { return source; }
                    callbacks.incrementAndGet();
                    throw new AssertionError("mapper facade callback: " + method);
                });
        }
        // The facade hides a live mapper cache. The other holders retain writers independently of empty mapper caches.
        if (!scenario.startsWith("facade")) { mapper.getClass().getMethod("clearCaches").invoke(mapper); }
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            assertTrue(guard(context).allows(change), "empty context control");
            context.getBeanFactory().registerSingleton("holder", holder);
            if (!scenario.startsWith("facade")) { context.getBeanFactory().registerSingleton("mapper", mapper); }
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, callbacks.get(), "inspection must not execute advice, target acquisition or target-class callbacks");
            assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (!scenario.startsWith("facade")) { assertEmptyMapperCaches(mapper, version); }
            if (mutate) {
                // Read the retained state directly, never execute its owning codec, proxy or target source.
                assertEquals("{\"value\":\"old\"}", json(scenario.startsWith("facade") ? mapper : writer, new PrebuiltComponent()));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, scenario + " retained state pre-check"),
                () -> assertFalse(after, scenario + " retained state post-check"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void advisedAtomicReferenceTargetVetoesWithoutUnwrapping(final boolean subclass) throws Exception {
        final Object writer = new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class);
        final AtomicReference<Object> reference = subclass ? new AtomicReference<>(writer) {
            private static final long serialVersionUID = 1L;
        } : new AtomicReference<>(writer);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("proxy", advisedProxy(new org.springframework.aop.target.SingletonTargetSource(reference)));
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change), "advised atomic target pre-check"),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change), "advised atomic target post-check"),
                () -> assertSame(writer, reference.get()));
        }
    }

    @ParameterizedTest @CsvSource({"2,direct", "2,list", "2,optional", "2,bean",
        "3,direct", "3,list", "3,optional", "3,bean"})
    void retainedSequenceWriterVetoesWithoutExecution(final int version, final String ownership) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object prefetch = cacheField(writer, "_prefetch");
        final Object serializer = cacheField(prefetch, "valueSerializer");
        assertNotNull(serializer, "fixture must retain a prefetched property table");
        final Object sequence;
        // Exercise the same constructor/prefetch transfer as writeValues, without opening or executing a writer.
        // A null generator ensures there is no output resource to flush or close.
        if (version == 2) {
            final var provider = (com.fasterxml.jackson.databind.ser.DefaultSerializerProvider)
                ((com.fasterxml.jackson.databind.ObjectMapper) mapper).getSerializerProviderInstance();
            sequence = new com.fasterxml.jackson.databind.SequenceWriter(provider, null, false,
                (com.fasterxml.jackson.databind.ObjectWriter.Prefetch) prefetch);
        } else {
            final var contexts = (tools.jackson.databind.cfg.SerializationContexts) cacheField(writer, "_serializationContexts");
            final var provider = contexts.createContext((tools.jackson.databind.SerializationConfig) cacheField(writer, "_config"),
                (tools.jackson.databind.cfg.GeneratorSettings) cacheField(writer, "_generatorSettings"));
            sequence = new tools.jackson.databind.SequenceWriter(provider, null, false,
                (tools.jackson.databind.ObjectWriter.Prefetch) prefetch);
        }
        assertSame(serializer, cacheField(sequence, "_rootSerializer"));
        assertEquals(1, ((Object[]) cacheField(serializer, "_props")).length, "retained old property table");
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        assertEmptyMapperCaches(mapper, version);
        final Object retained = switch (ownership) {
            case "direct", "bean" -> sequence;
            case "list" -> List.of(sequence);
            case "optional" -> Optional.of(sequence);
            default -> throw new IllegalArgumentException(ownership);
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(policy.allows(change), "cleared mapper alone: pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "cleared mapper alone: post-check"));
            context.getBeanFactory().registerSingleton("holder", ownership.equals("bean")
                ? sequence : new CodecHoldingConverter(retained));
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEmptyMapperCaches(mapper, version);
            assertAll(() -> assertFalse(before, "retained sequence writer pre-check: " + ownership),
                () -> assertFalse(after, "retained sequence writer post-check: " + ownership),
                () -> assertSame(serializer, cacheField(sequence, "_rootSerializer")),
                () -> assertNull(cacheField(sequence, "_generator")),
                () -> assertEquals(false, cacheField(sequence, "_closed")));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void singletonRetainedSerializerVetoesAfterMapperEviction(final int version) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final Object properties = cacheField(serializer, "_props");
        assertEquals(1, ((Object[]) properties).length, "retained old property table");
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        assertEmptyMapperCaches(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("mapper", mapper);
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(policy.allows(change), "empty mapper pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "empty mapper post-check"));
            context.getBeanFactory().registerSingleton("serializer", serializer);
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEmptyMapperCaches(mapper, version);
            assertAll(() -> assertFalse(before, "singleton retained serializer pre-check"),
                () -> assertFalse(after, "singleton retained serializer post-check"),
                () -> assertSame(properties, cacheField(serializer, "_props")),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void independentlyRetainedConverterCodecVetoes(final int version, final boolean container) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        if (version == 2) { ((com.fasterxml.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        else { ((tools.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        assertNull(((AtomicReference<?>) cacheField(serializerCache(mapper), "_readOnlyMap")).get());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertTrue(guard(context).allows(change), "cleared mapper alone is eligible");
            context.getBeanFactory().registerSingleton("converter",
                new CodecHoldingConverter(container ? List.of(serializer) : serializer));
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "converter retains independent codec pre-check"),
                () -> assertFalse(after, "converter retains independent codec post-check"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
        }
    }

    private static final class RetainingTemporalField implements java.time.temporal.TemporalField {
        private final RetainedConfigurationWriter retained;
        RetainingTemporalField(final RetainedConfigurationWriter retained) { this.retained = retained; }
        @Override public java.time.temporal.TemporalUnit getBaseUnit() { throw new AssertionError("formatter callback"); }
        @Override public java.time.temporal.TemporalUnit getRangeUnit() { throw new AssertionError("formatter callback"); }
        @Override public java.time.temporal.ValueRange range() { throw new AssertionError("formatter callback"); }
        @Override public boolean isDateBased() { throw new AssertionError("formatter callback"); }
        @Override public boolean isTimeBased() { throw new AssertionError("formatter callback"); }
        @Override public boolean isSupportedBy(final java.time.temporal.TemporalAccessor temporal) {
            throw new AssertionError("formatter callback");
        }
        @Override public java.time.temporal.ValueRange rangeRefinedBy(final java.time.temporal.TemporalAccessor temporal) {
            throw new AssertionError("formatter callback");
        }
        @Override public long getFrom(final java.time.temporal.TemporalAccessor temporal) { return retained.includesAdded() ? 1 : 0; }
        @Override public <R extends java.time.temporal.Temporal> R adjustInto(final R temporal, final long value) {
            throw new AssertionError("formatter callback");
        }
    }

    @Test
    void customJavaTimeFormatterRetainingWriterVetoesWithoutCallbacks() throws Exception {
        final var retained = new RetainedConfigurationWriter(3);
        final var formatter = new java.time.format.DateTimeFormatterBuilder().appendValue(new RetainingTemporalField(retained))
            .toFormatter();
        final var serializer = new tools.jackson.databind.ext.javatime.ser.LocalDateSerializer(formatter);
        final var mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(
            new tools.jackson.databind.module.SimpleModule().addSerializer(java.time.LocalDate.class, serializer)).build();
        assertSame(formatter, cacheField(serializer, "_formatter"));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "formatter retains writer pre-check"),
                () -> assertFalse(after, "formatter retains writer post-check"),
                () -> assertEquals(0, retained.calls.get(), "formatter must not execute"));
        }
    }

    private static final class RetainingCoercionConfigs extends tools.jackson.databind.cfg.CoercionConfigs {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter retained;
        RetainingCoercionConfigs(final RetainedConfigurationWriter retained) { this.retained = retained; }
        @Override public tools.jackson.databind.cfg.CoercionAction findCoercion(
            final tools.jackson.databind.DeserializationConfig config, final tools.jackson.databind.type.LogicalType target,
            final Class<?> type, final tools.jackson.databind.cfg.CoercionInputShape input) {
            return retained.includesAdded() ? tools.jackson.databind.cfg.CoercionAction.AsEmpty
                : tools.jackson.databind.cfg.CoercionAction.AsNull;
        }
    }

    @Test
    void customCoercionConfigurationRetainingWriterVetoesWithoutCallbacks() throws Exception {
        final var retained = new RetainedConfigurationWriter(3);
        final var coercions = new RetainingCoercionConfigs(retained);
        final var builder = new tools.jackson.databind.json.JsonMapper.Builder(new tools.jackson.core.json.JsonFactory()) {
            @Override public tools.jackson.databind.DeserializationConfig buildDeserializationConfig(
                final tools.jackson.databind.cfg.ConfigOverrides overrides, final tools.jackson.databind.introspect.MixInHandler mixins,
                final tools.jackson.databind.type.TypeFactory types, final tools.jackson.databind.introspect.ClassIntrospector introspector,
                final tools.jackson.databind.jsontype.SubtypeResolver subtypes, final tools.jackson.databind.util.RootNameLookup roots,
                final tools.jackson.databind.cfg.CoercionConfigs defaults) {
                return super.buildDeserializationConfig(overrides, mixins, types, introspector, subtypes, roots, coercions);
            }
        };
        final var mapper = builder.build();
        assertSame(coercions, cacheField(cacheField(mapper, "_deserializationConfig"), "_coercionConfigs"));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "coercion configuration retains writer pre-check"),
                () -> assertFalse(after, "coercion configuration retains writer post-check"),
                () -> assertEquals(0, retained.calls.get(), "findCoercion must not execute"));
        }
    }

    @Test
    @SuppressWarnings("removal")
    void defaultJackson2ConverterModuleRegistrationsRemainEligible() throws Exception {
        final var converter = new MappingJackson2HttpMessageConverter();
        assertFalse(converter.getObjectMapper().getRegisteredModuleIds().isEmpty());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", converter);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertTrue(policy.allows(change));
            assertTrue(policy.allowsAfterRedefinition(change));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"jdk8", "parameters", "time"})
    void exactStockJackson2ModulesKeepStructuralEditEligible(final String kind) throws Exception {
        final com.fasterxml.jackson.databind.Module module = switch (kind) {
            case "jdk8" -> new com.fasterxml.jackson.datatype.jdk8.Jdk8Module();
            case "parameters" -> new com.fasterxml.jackson.module.paramnames.ParameterNamesModule();
            case "time" -> new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule();
            default -> throw new IllegalArgumentException(kind);
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", new com.fasterxml.jackson.databind.ObjectMapper().registerModule(module));
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertTrue(policy.allows(change), kind);
            assertTrue(policy.allowsAfterRedefinition(change), kind);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"serializerProvider", "deserializerProvider", "typeModifier",
        "serializerModifier", "deserializerModifier", "timeRegistration", "retainedModuleRegistration", "parameterExtractor", "mixin", "moduleId"})
    @SuppressWarnings({"removal", "deprecation"})
    void customizedJackson2StockCollaboratorsStillVeto(final String kind) throws Exception {
        final var converter = new MappingJackson2HttpMessageConverter();
        final var mapper = converter.getObjectMapper();
        final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
        switch (kind) {
            case "serializerProvider" -> mapper.registerModule(new com.fasterxml.jackson.databind.module.SimpleModule() {
                private static final long serialVersionUID = 1L;
                @Override public void setupModule(final SetupContext context) {
                    context.addSerializers(new com.fasterxml.jackson.datatype.jdk8.Jdk8Serializers() {
                        private static final long serialVersionUID = 1L;
                    });
                }
            });
            case "deserializerProvider" -> mapper.registerModule(new com.fasterxml.jackson.databind.module.SimpleModule() {
                private static final long serialVersionUID = 1L;
                @Override public void setupModule(final SetupContext context) {
                    context.addDeserializers(new com.fasterxml.jackson.datatype.jdk8.Jdk8Deserializers() {
                        private static final long serialVersionUID = 1L;
                    });
                }
            });
            case "typeModifier" -> mapper.setTypeFactory(mapper.getTypeFactory().withModifier(
                new com.fasterxml.jackson.datatype.jdk8.Jdk8TypeModifier() { private static final long serialVersionUID = 1L; }));
            case "serializerModifier" -> module.setSerializerModifier(
                new com.fasterxml.jackson.datatype.jsr310.ser.JavaTimeSerializerModifier(true) {
                    private static final long serialVersionUID = 1L;
                });
            case "deserializerModifier" -> module.setDeserializerModifier(
                new com.fasterxml.jackson.datatype.jsr310.deser.JavaTimeDeserializerModifier(true) {
                    private static final long serialVersionUID = 1L;
                });
            case "timeRegistration", "retainedModuleRegistration" -> {
                final var time = new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule();
                mapper.disable(com.fasterxml.jackson.databind.MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS);
                if (kind.equals("retainedModuleRegistration")) { mapper.registerModule(time); }
                time.addSerializer(java.time.LocalDate.class, new com.fasterxml.jackson.datatype.jsr310.ser.LocalDateSerializer(
                    new java.time.format.DateTimeFormatterBuilder().appendValue(
                        new RetainingTemporalField(new RetainedConfigurationWriter(2))).toFormatter()));
                if (kind.equals("timeRegistration")) { mapper.registerModule(time); }
            }
            case "parameterExtractor" -> setCacheField(cacheField(mapper.getSerializationConfig().getAnnotationIntrospector(), "_primary"),
                "parameterExtractor", null);
            case "mixin" -> mapper.addMixIn(PrebuiltComponent.class, WrapperMixIn.class);
            case "moduleId" -> {
                mapper.disable(com.fasterxml.jackson.databind.MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS);
                mapper.registerModule(new com.fasterxml.jackson.databind.module.SimpleModule("jackson-datatype-jsr310") {
                    private static final long serialVersionUID = 1L;
                    @Override public Object getTypeId() { return "jackson-datatype-jsr310"; }
                    @Override public void setupModule(final SetupContext context) {
                        context.addSerializers(new com.fasterxml.jackson.datatype.jdk8.Jdk8Serializers() {
                            private static final long serialVersionUID = 1L;
                        });
                    }
                });
            }
            default -> throw new IllegalArgumentException(kind);
        }
        mapper.registerModule(module);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", converter);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertFalse(policy.allows(change), kind);
            assertFalse(policy.allowsAfterRedefinition(change), kind);
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void exactStandardCoercionConfigurationRemainsEligible(final int version) throws Exception {
        final Object mapper;
        if (version == 2) {
            final var jackson2 = new com.fasterxml.jackson.databind.ObjectMapper();
            jackson2.coercionConfigDefaults().setAcceptBlankAsEmpty(true);
            jackson2.coercionConfigFor(Integer.class).setCoercion(com.fasterxml.jackson.databind.cfg.CoercionInputShape.EmptyString,
                com.fasterxml.jackson.databind.cfg.CoercionAction.AsEmpty);
            jackson2.coercionConfigFor(com.fasterxml.jackson.databind.type.LogicalType.Integer)
                .setCoercion(com.fasterxml.jackson.databind.cfg.CoercionInputShape.EmptyArray,
                    com.fasterxml.jackson.databind.cfg.CoercionAction.AsNull);
            mapper = jackson2;
        } else {
            mapper = tools.jackson.databind.json.JsonMapper.builder().withCoercionConfigDefaults(config -> config.setAcceptBlankAsEmpty(true))
                .withCoercionConfig(Integer.class, config -> config.setCoercion(tools.jackson.databind.cfg.CoercionInputShape.EmptyString,
                    tools.jackson.databind.cfg.CoercionAction.AsEmpty))
                .withCoercionConfig(tools.jackson.databind.type.LogicalType.Integer, config -> config.setCoercion(
                    tools.jackson.databind.cfg.CoercionInputShape.EmptyArray, tools.jackson.databind.cfg.CoercionAction.AsNull)).build();
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertTrue(policy.allows(change));
            assertTrue(policy.allowsAfterRedefinition(change));
        }
    }

    @ParameterizedTest @CsvSource({"2,target", "3,target", "2,mixin", "3,mixin", "2,additional", "3,additional"})
    void onlyExactDefaultProblemDetailMixInIsEligible(final int version, final String custom) throws Exception {
        final Class<?> target = custom.equals("target") ? PrebuiltComponent.class : org.springframework.http.ProblemDetail.class;
        final Class<?> mixIn = custom.equals("mixin") ? WrapperMixIn.class
            : org.springframework.http.converter.json.ProblemDetailJacksonMixin.class;
        final Object mapper;
        if (version == 2) {
            final var jackson2 = new com.fasterxml.jackson.databind.ObjectMapper().addMixIn(target, mixIn);
            if (custom.equals("additional")) { jackson2.addMixIn(PrebuiltComponent.class, WrapperMixIn.class); }
            mapper = jackson2;
        } else {
            final var builder = tools.jackson.databind.json.JsonMapper.builder().addMixIn(target, mixIn);
            if (custom.equals("additional")) { builder.addMixIn(PrebuiltComponent.class, WrapperMixIn.class); }
            mapper = builder.build();
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertFalse(policy.allows(change));
            assertFalse(policy.allowsAfterRedefinition(change));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void exactDefaultProblemDetailMixInOnlyPermitsDisjointChanges(final int version) throws Exception {
        final Class<?> target = org.springframework.http.ProblemDetail.class;
        final Class<?> mixIn = org.springframework.http.converter.json.ProblemDetailJacksonMixin.class;
        final Object mapper = version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper().addMixIn(target, mixIn)
            : tools.jackson.databind.json.JsonMapper.builder().addMixIn(target, mixIn).build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertTrue(policy.allows(change));
            assertTrue(policy.allowsAfterRedefinition(change));
            for (final Class<?> type : List.of(target, mixIn)) {
                assertFalse(policy.allows(request(type)));
                assertFalse(policy.allowsAfterRedefinition(request(type)));
            }
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void serializerCacheVetoIsReadOnlyAndLeavesUncachedClassEligible(final int version) throws Exception {
        final Object mapper = mapper(version);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(Dto.class)));
            assertEquals("{\"value\":\"old\"}", json(mapper, new Dto()));
            assertFalse(guard(context).allows(request(Dto.class)));
            assertTrue(guard(context).allows(request(Other.class)));
            assertEquals("{\"value\":\"old\"}", json(mapper, new Dto()));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void deserializerRootNamesAndNestedCompanionsVeto(final int version) throws Exception {
        try (var context = new GenericApplicationContext()) {
            final Object mapper = mapper(version);
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            mapper.getClass().getMethod("readValue", String.class, Class.class)
                .invoke(mapper, "{\"value\":\"read\"}", Dto.class);
            assertFalse(guard(context).allows(request(Dto.class)));
            if (mapper instanceof com.fasterxml.jackson.databind.ObjectMapper jackson2) {
                jackson2.getSerializationConfig().findRootName(Other.class);
            } else {
                final var jackson3 = (tools.jackson.databind.ObjectMapper) mapper;
                jackson3.serializationConfig().findRootName(jackson3._serializationContext(), Other.class);
            }
            assertFalse(guard(context).allows(request(Other.class)));
            json(mapper, new Outer.Nested());
            assertFalse(guard(context).allows(request(Outer.class)));
        }
    }

    @Test
    @SuppressWarnings("removal")
    void discoversParentConverterAndAdapterMappersWithoutCreatingLazyBeansOrProducts() throws Exception {
        final AtomicInteger creations = new AtomicInteger();
        try (var parent = new GenericApplicationContext(); var context = new GenericApplicationContext(parent)) {
            final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            json(mapper, new Dto());
            final var converter = new MappingJackson2HttpMessageConverter(mapper);
            final var adapter = new RequestMappingHandlerAdapter();
            adapter.setMessageConverters(List.of(converter));
            parent.getBeanFactory().registerSingleton("adapter", adapter);
            parent.refresh();
            context.registerBean("lazyMapper", com.fasterxml.jackson.databind.ObjectMapper.class, () -> {
                creations.incrementAndGet();
                return new com.fasterxml.jackson.databind.ObjectMapper();
            }, definition -> definition.setLazyInit(true));
            context.getBeanFactory().registerSingleton("factory", new FactoryBean<Object>() {
                public Object getObject() { creations.incrementAndGet(); return mapper; }
                public Class<?> getObjectType() { return Object.class; }
            });
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
            assertEquals(0, creations.get());
            parent.getDefaultListableBeanFactory().destroySingleton("adapter");
            parent.getBeanFactory().registerSingleton("converter", converter);
            assertFalse(guard(context).allows(request(Dto.class)));
        }
    }

    @Test
    void absenceReturnsOriginalApprovalWithoutTouchingContext() {
        final EnhancedRedefinitionPolicy approval = ignored -> true;
        assertSame(approval, JacksonEnhancedRedefinitionPolicy.guard(new ClassLoader(null) {},
            () -> { throw new AssertionError("context accessed"); }, approval));
    }

    @Test
    void initializedSharedMapperIsCheckedWithoutAContextBean() throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final Class<?> holder = Class.forName("tools.jackson.databind.json.JsonMapper$SharedWrapper", false,
                getClass().getClassLoader());
            final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            final var field = unsafeClass.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            final Object unsafe = field.get(null);
            final var query = unsafeClass.getMethod("shouldBeInitialized", Class.class);
            final Object before = query.invoke(unsafe, holder);
            assertTrue(guard(context).allows(request(SharedDto.class)));
            assertEquals(before, query.invoke(unsafe, holder));
            final var shared = tools.jackson.databind.json.JsonMapper.shared();
            json(shared, new SharedDto());
            assertFalse(guard(context).allows(request(SharedDto.class)));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    @SuppressWarnings("removal")
    void discoversPerTypeConverterRegistrationsAndMultipartConverters(final int version) throws Exception {
        final Object cached = mapper(version);
        json(cached, new Dto());
        final org.springframework.http.converter.HttpMessageConverter<?> converter;
        if (version == 2) {
            final var jackson2 = new MappingJackson2HttpMessageConverter(new com.fasterxml.jackson.databind.ObjectMapper());
            jackson2.registerObjectMappersForType(Dto.class, entries -> entries.put(
                org.springframework.http.MediaType.APPLICATION_JSON, (com.fasterxml.jackson.databind.ObjectMapper) cached));
            converter = jackson2;
        } else {
            final var jackson3 = new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter(
                tools.jackson.databind.json.JsonMapper.builder().build());
            jackson3.registerMappersForType(Dto.class, entries -> entries.put(
                org.springframework.http.MediaType.APPLICATION_JSON, (tools.jackson.databind.json.JsonMapper) cached));
            converter = jackson3;
        }
        final var multipart = new org.springframework.http.converter.FormHttpMessageConverter();
        multipart.setPartConverters(List.of(converter));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("multipart", multipart);
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
            assertTrue(guard(context).allows(request(Other.class)));
        }
    }

    @Test
    void cachedFactoryProductIsDiscoveredWithoutCreatingAnotherProduct() throws Exception {
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final AtomicInteger creations = new AtomicInteger();
        json(mapper, new Dto());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("factory", new FactoryBean<Object>() {
                public Object getObject() { creations.incrementAndGet(); return mapper; }
                public Class<?> getObjectType() { return Object.class; }
            });
            context.refresh();
            assertSame(mapper, context.getBean("factory"));
            assertFalse(guard(context).allows(request(Dto.class)));
            assertEquals(1, creations.get());
        }
    }

    @Test
    void inspectionFailureAndRelevantProxyVetoWithoutObtainingTarget() throws Exception {
        assertFalse(JacksonEnhancedRedefinitionPolicy.guard(getClass().getClassLoader(),
            () -> { throw new IllegalStateException("inspection failure"); }, ignored -> true).allows(request(Dto.class)));
        final var factory = new org.springframework.aop.framework.ProxyFactory();
        final AtomicInteger targets = new AtomicInteger();
        factory.setTargetSource(new org.springframework.aop.TargetSource() {
            public Class<?> getTargetClass() { return com.fasterxml.jackson.databind.ObjectMapper.class; }
            public boolean isStatic() { return false; }
            public Object getTarget() { targets.incrementAndGet(); throw new AssertionError("getTarget"); }
            public void releaseTarget(final Object target) { }
        });
        factory.setProxyTargetClass(true);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("proxy", factory.getProxy());
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
            assertEquals(0, targets.get());
        }
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @SuppressWarnings("removal")
    void opaqueConverterProxiesVetoWithoutObtainingTargets(final boolean cglib, final boolean bean) throws Exception {
        final AtomicInteger targets = new AtomicInteger();
        final var factory = new org.springframework.aop.framework.ProxyFactory();
        factory.setInterfaces(org.springframework.http.converter.HttpMessageConverter.class);
        factory.setProxyTargetClass(cglib);
        factory.setOpaque(true);
        factory.setTargetSource(new org.springframework.aop.TargetSource() {
            public Class<?> getTargetClass() { return MappingJackson2HttpMessageConverter.class; }
            public boolean isStatic() { return false; }
            public Object getTarget() { targets.incrementAndGet(); throw new AssertionError("getTarget"); }
            public void releaseTarget(final Object target) { }
        });
        final var proxy = (org.springframework.http.converter.HttpMessageConverter<?>) factory.getProxy();
        assertFalse(proxy instanceof org.springframework.aop.framework.Advised);
        try (var context = new GenericApplicationContext()) {
            final var adapter = new RequestMappingHandlerAdapter();
            adapter.setMessageConverters(List.of(proxy));
            context.getBeanFactory().registerSingleton("holder", bean ? proxy : adapter);
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)), "cglib=" + cglib + ", bean=" + bean);
            assertEquals(0, targets.get());
        }
    }

    @Test
    void byteBuddyNamedConverterVetoes() throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new Opaque$ByteBuddy$Converter());
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
        }
    }

    @Test
    void opaqueConverterListVetoDoesNotInvokeProxy() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        @SuppressWarnings("unchecked")
        final List<org.springframework.http.converter.HttpMessageConverter<?>> converters =
            (List<org.springframework.http.converter.HttpMessageConverter<?>>) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {List.class}, (proxy, method, arguments) -> {
                    calls.incrementAndGet();
                    throw new AssertionError("Opaque list invoked: " + method);
                });
        final var adapter = new RequestMappingHandlerAdapter();
        final var field = RequestMappingHandlerAdapter.class.getDeclaredField("messageConverters");
        field.setAccessible(true);
        field.set(adapter, converters);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("adapter", adapter);
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
            assertEquals(0, calls.get());
        }
    }

    @ParameterizedTest @CsvSource({"2,base", "3,base", "2,middle", "3,middle", "2,contract", "3,contract",
        "2,subcontract", "3,subcontract", "2,enclosing", "3,enclosing"})
    void cachedTypeDependenciesVetoWithoutChangingCaches(final int version, final String dependency) throws Exception {
        final Object mapper = mapper(version);
        final Class<?> changed = switch (dependency) {
            case "base" -> Base.class;
            case "middle" -> Middle.class;
            case "contract" -> Contract.class;
            case "subcontract" -> Subcontract.class;
            case "enclosing" -> Outer.class;
            default -> throw new IllegalArgumentException(dependency);
        };
        final Object value = switch (dependency) {
            case "base", "middle" -> new Child();
            case "contract", "subcontract" -> new Implementation();
            case "enclosing" -> new NestedChild();
            default -> throw new IllegalArgumentException(dependency);
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(changed)));
            final String before = json(mapper, value);
            assertFalse(guard(context).allows(request(changed)), dependency);
            assertFalse(guard(context).allows(request(JacksonEnhancedRedefinitionPolicyTest.class)), "nest host");
            assertTrue(guard(context).allows(request(Other.class)));
            assertEquals(before, json(mapper, value));
        }
    }

    @Test
    void collectionProxyIsNotTraversedOrInitialized() throws Exception {
        final var proxy = new org.springframework.aop.framework.ProxyFactory();
        proxy.setInterfaces(List.class);
        final AtomicInteger targets = new AtomicInteger();
        proxy.setTargetSource(new org.springframework.aop.TargetSource() {
            public Class<?> getTargetClass() { return List.class; }
            public boolean isStatic() { return false; }
            public Object getTarget() { targets.incrementAndGet(); throw new AssertionError("getTarget"); }
            public void releaseTarget(final Object target) { }
        });
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("listProxy", proxy.getProxy());
            context.getBeanFactory().registerSingleton("unrelatedIterable", new Iterable<Object>() {
                public java.util.Iterator<Object> iterator() { throw new AssertionError("unrelated bean traversal"); }
            });
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
            assertEquals(0, targets.get());
        }
    }

    @Test
    @SuppressWarnings("rawtypes")
    void lazyFactoryProxyWithNullObjectTypeVetoesWithoutCreatingBeanOrProduct() throws Exception {
        final AtomicInteger creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyFactory", RawNullTypeFactory.class, () -> {
                creations.incrementAndGet();
                return new RawNullTypeFactory(creations);
            }, definition -> definition.setLazyInit(true));
            final var source = lazySource(context, "lazyFactory");
            context.getBeanFactory().registerSingleton("lazyFactoryProxy", advisedProxy(source));
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
            assertEquals(0, creations.get());
            assertNull(targetClassField().get(source));
        }
    }

    @Test
    void nestedProxyFactoryVetoesWithoutCreatingLazyFactoryOrProduct() throws Exception {
        final AtomicInteger creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.registerBean("lazyFactory", RawNullTypeFactory.class, () -> {
                creations.incrementAndGet();
                return new RawNullTypeFactory(creations);
            }, definition -> definition.setLazyInit(true));
            final var innerSource = lazySource(context, "lazyFactory");
            final var nestedFactory = new org.springframework.aop.framework.ProxyFactoryBean();
            nestedFactory.setTargetSource(innerSource);
            final var outerSource = lazySource(context, "nestedFactory");
            context.getBeanFactory().registerSingleton("outerProxy", advisedProxy(outerSource));
            context.getBeanFactory().registerSingleton("nestedFactory", nestedFactory);
            final var policy = guard(context);
            assertEquals(0, creations.get(), "fixture must not initialize the lazy factory or product");
            assertFalse(policy.allows(request(Dto.class)));
            assertEquals(0, creations.get(), "inspection must not initialize the lazy factory or product");
            assertFalse(policy.allowsAfterRedefinition(request(Dto.class)));
            assertEquals(0, creations.get(), "post-check must not initialize the lazy factory or product");
            assertNull(targetClassField().get(innerSource));
            assertNull(targetClassField().get(outerSource));
        }
    }

    @Test
    void delegatingLazyTargetSourceVetoesWithoutCreatingLazyFactoryOrProduct() throws Exception {
        final AtomicInteger creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.registerBean("lazyFactory", RawNullTypeFactory.class, () -> {
                creations.incrementAndGet();
                return new RawNullTypeFactory(creations);
            }, definition -> definition.setLazyInit(true));
            final var source = lazySource(context, "lazyFactory");
            final var wrapper = new org.springframework.aop.TargetSource() {
                @Override public Class<?> getTargetClass() { return source.getTargetClass(); }
                @Override public boolean isStatic() { return false; }
                @Override public Object getTarget() { throw new AssertionError("getTarget"); }
                @Override public void releaseTarget(final Object target) { }
            };
            context.getBeanFactory().registerSingleton("delegatingProxy", advisedProxy(wrapper));
            final var policy = guard(context);
            assertEquals(0, creations.get(), "fixture must not initialize the lazy factory or product");
            assertFalse(policy.allows(request(Dto.class)));
            assertEquals(0, creations.get(), "inspection must not initialize the lazy factory or product");
            assertFalse(policy.allowsAfterRedefinition(request(Dto.class)));
            assertEquals(0, creations.get(), "post-check must not initialize the lazy factory or product");
            assertNull(targetClassField().get(source));
        }
    }

    @Test
    void unrelatedLazyProxyVetoesWithoutCreatingTarget() throws Exception {
        final AtomicInteger creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazyOther", Other.class, () -> {
                creations.incrementAndGet();
                return new Other();
            }, definition -> definition.setLazyInit(true));
            final var source = lazySource(context, "lazyOther");
            context.getBeanFactory().registerSingleton("lazyOtherProxy", advisedProxy(source));
            context.refresh();
            assertFalse(guard(context).allows(request(Dto.class)));
            assertEquals(0, creations.get());
            assertNull(targetClassField().get(source));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"singleton", "empty", "swappable", "cached", "subclass"})
    void passiveTargetSourcesDoNotInvokeUnknownTypeOrTargetMethods(final String kind) throws Exception {
        final var cached = new org.springframework.aop.target.SingletonTargetSource(new Other()) {
            @Override public Class<?> getTargetClass() { throw new AssertionError("getTargetClass"); }
            @Override public Object getTarget() { throw new AssertionError("getTarget"); }
        };
        final org.springframework.aop.TargetSource source = switch (kind) {
            case "singleton" -> new org.springframework.aop.target.SingletonTargetSource(new Other());
            case "empty" -> org.springframework.aop.target.EmptyTargetSource.forClass(Other.class);
            case "swappable" -> new org.springframework.aop.target.HotSwappableTargetSource(new Other());
            case "subclass" -> cached;
            case "cached" -> new org.springframework.aop.TargetSource() {
                private final Object target = new Other();
                @Override public Class<?> getTargetClass() { throw new AssertionError("getTargetClass"); }
                @Override public boolean isStatic() { return false; }
                @Override public Object getTarget() { throw new AssertionError("getTarget"); }
                @Override public void releaseTarget(final Object value) { }
            };
            default -> throw new IllegalArgumentException(kind);
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("passiveProxy", advisedProxy(source));
            final var policy = guard(context);
            final boolean knownLayout = List.of("singleton", "empty", "swappable").contains(kind);
            assertEquals(knownLayout, policy.allows(request(Dto.class)));
            assertEquals(knownLayout, policy.allowsAfterRedefinition(request(Dto.class)));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void cachedStructuralDtoRebuildsAndServesNewShapeOverHttp(final int version) throws Exception {
        reload(version, "cached");
    }

    @Test void uncachedStructuralClassStaysEnhanced() throws Exception { reload(2, "uncached"); }
    @Test void failedInspectionRebuildsBeforeMutation() throws Exception { reload(2, "failure"); }
    @Test void cachedDtoBodyEditNeverAccessesJacksonOrContext() throws Exception { reload(2, "body"); }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void requestCachingOldShapeBetweenScanAndMutationRebuilds(final int version) throws Exception {
        reload(version, "window");
    }

    @Test
    void evictedBaseKeyDoesNotHideWrapperCodecDependency() throws Exception {
        final var mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().cacheProvider(
            com.fasterxml.jackson.databind.cfg.DefaultCacheProvider.builder().maxDeserializerCacheSize(1).build()).build();
        mapper.readValue("{\"bean\":{\"inherited\":\"cached\"}}", Wrapper.class);
        final var cache = (com.fasterxml.jackson.databind.util.LookupCache<?, ?>) cacheField(
            cacheField(mapper.getDeserializationContext(), "_cache"), "_cachedDeserializers");
        final java.util.Set<Class<?>> keys = new java.util.HashSet<>();
        cache.contents((key, value) -> keys.add(((com.fasterxml.jackson.databind.JavaType) key).getRawClass()));
        assertEquals(java.util.Set.of(Wrapper.class), keys, "Base key must really be evicted");
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Base.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,field", "3,field", "2,generic", "3,generic", "2,getter", "3,getter",
        "2,setter", "3,setter", "2,record", "3,record", "2,recursive", "3,recursive"})
    void rootWrapperRetainsPropertyDependenciesAfterNestedCacheEviction(final int version, final String kind)
        throws Exception {
        final Class<?> wrapper = switch (kind) {
            case "field" -> Wrapper.class;
            case "generic" -> GenericWrapper.class;
            case "getter" -> GetterWrapper.class;
            case "setter" -> SetterWrapper.class;
            case "record" -> RecordWrapper.class;
            case "recursive" -> RecursiveWrapper.class;
            default -> throw new IllegalArgumentException(kind);
        };
        final Object mapper = mapper(version);
        mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper, "{}", wrapper);
        final Object contexts = cacheField(mapper, version == 2 ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        cache.getClass().getMethod("clear").invoke(cache);
        final var roots = (java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers");
        assertEquals(1, roots.size());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Base.class)), kind);
            assertFalse(guard(context).allows(request(Other.class)), "open properties cannot prove disjointness");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void polymorphicPropertyGraphFailsClosed(final int version) throws Exception {
        for (final Class<?> type : List.of(PolymorphicWrapper.class, Subtypes.class)) {
            final Object mapper = mapper(version);
            json(mapper, type.getConstructor().newInstance());
            try (var context = new GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("mapper", mapper);
                context.refresh();
                assertFalse(guard(context).allows(request(Other.class)));
            }
        }
    }

    @ParameterizedTest @CsvSource({"2,accessor", "3,accessor", "2,generic", "3,generic", "2,getter", "3,getter",
        "2,jackson3", "3,jackson3", "2,creator", "3,creator",
        "2,factory", "3,factory", "2,object", "3,object", "2,unbounded", "3,unbounded", "2,mixin", "3,mixin"})
    void annotatedAndOpenPropertyGraphsFailClosed(final int version, final String kind) throws Exception {
        propertyGraphProbe(version, kind);
    }

    static void propertyGraphProbe(final int version, final String kind) throws Exception {
        final Class<?> wrapper = switch (kind) {
            case "accessor" -> AnnotatedAccessorWrapper.class;
            case "generic" -> AnnotatedGenericWrapper.class;
            case "getter" -> AnnotatedGetterWrapper.class;
            case "jackson3" -> Jackson3AnnotatedWrapper.class;
            case "creator" -> CreatorWrapper.class;
            case "factory" -> FactoryWrapper.class;
            case "object" -> ObjectWrapper.class;
            case "unbounded" -> UnboundedWrapper.class;
            case "mixin" -> MixInWrapper.class;
            default -> throw new IllegalArgumentException(kind);
        };
        final Object mapper = kind.equals("mixin")
            ? version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper().addMixIn(wrapper, WrapperMixIn.class)
                : tools.jackson.databind.json.JsonMapper.builder().addMixIn(wrapper, WrapperMixIn.class).build()
            : mapper(version);
        if (kind.equals("object")) {
            assertEquals("{\"bean\":{\"inherited\":\"base\"}}", json(mapper, new ObjectWrapper()));
            if (mapper instanceof com.fasterxml.jackson.databind.ObjectMapper jackson2) {
                jackson2.getSerializerProvider().flushCachedSerializers();
            } else {
                ((tools.jackson.databind.ObjectMapper) mapper).clearCaches();
            }
        }
        mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper, "{}", wrapper);
        final Object contexts = cacheField(mapper, version == 2 ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        cache.getClass().getMethod("clear").invoke(cache);
        assertEquals(1, ((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).size());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Base.class)), kind);
            assertFalse(guard(context).allows(request(Other.class)), "unknown runtime/member relevance");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void abstractAndInterfacePropertiesCannotProveDisjointness(final int version) throws Exception {
        for (final Class<?> wrapper : List.of(InterfaceWrapper.class, AbstractWrapper.class)) {
            final Object mapper = mapper(version);
            json(mapper, wrapper.getConstructor().newInstance());
            try (var context = new GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("mapper", mapper);
                context.refresh();
                assertFalse(guard(context).allows(request(wrapper == InterfaceWrapper.class
                    ? Implementation.class : ConcreteBean.class)));
                assertFalse(guard(context).allows(request(Other.class)));
            }
        }
    }

    @ParameterizedTest @CsvSource({"2,object", "3,object", "2,nested", "3,nested", "2,erased", "3,erased",
        "2,wildcard", "3,wildcard", "2,interface", "3,interface", "2,abstract", "3,abstract",
        "2,nonfinal", "3,nonfinal", "2,bundle", "3,bundle", "2,bundlegetter", "3,bundlegetter",
        "2,bundlecreator", "3,bundlecreator", "2,rootserializer", "3,rootserializer"})
    void roundFourGraphsFailClosed(final int version, final String kind) throws Exception {
        roundFourProbe(version, kind);
    }

    static void roundFourProbe(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        Class<?> changed = Base.class;
        if (kind.equals("rootserializer")) {
            final var value = new java.util.HashMap<String, Object>();
            value.put("bean", new Base());
            assertEquals("{\"bean\":{\"inherited\":\"base\"}}", json(mapper, value));
            final Object contexts = cacheField(mapper, version == 2 ? "_serializerProvider" : "_serializationContexts");
            final Object cache = cacheField(cacheField(contexts, version == 2 ? "_serializerCache" : "_cache"), "_sharedMap");
            final var retained = new java.util.HashMap<Object, Object>();
            cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
                (java.util.function.BiConsumer<Object, Object>) (key, codec) -> {
                    try {
                        final Object raw = cacheField(key, "_class");
                        final Object type = cacheField(key, "_type");
                        if (raw == java.util.HashMap.class || type != null && type.getClass()
                            .getMethod("getRawClass").invoke(type) == java.util.HashMap.class) {
                            retained.put(key, codec);
                        }
                    } catch (final Exception failure) { throw new IllegalStateException(failure); }
                });
            assertFalse(retained.isEmpty(), "root map serializer must remain cached");
            cache.getClass().getMethod("clear").invoke(cache);
            for (final var entry : retained.entrySet()) {
                cache.getClass().getMethod("put", Object.class, Object.class).invoke(cache, entry.getKey(), entry.getValue());
            }
        } else if (List.of("object", "nested", "erased").contains(kind)) {
            final var declared = ContainerTypes.class.getField(kind).getGenericType();
            final Object factory = mapper.getClass().getMethod("getTypeFactory").invoke(mapper);
            final Object type = factory.getClass().getMethod("constructType", java.lang.reflect.Type.class).invoke(factory, declared);
            final Class<?> javaType = Class.forName((version == 2 ? "com.fasterxml.jackson" : "tools.jackson") + ".databind.JavaType");
            mapper.getClass().getMethod("readValue", String.class, javaType).invoke(mapper, kind.equals("object") ? "{}" : "[]", type);
            clearNestedDeserializers(mapper, version);
        } else {
            final Class<?> wrapper = switch (kind) {
                case "wildcard" -> WildcardWrapper.class;
                case "interface" -> InterfaceWrapper.class;
                case "abstract" -> AbstractWrapper.class;
                case "nonfinal" -> OpenWrapper.class;
                case "bundle" -> BundledSetterWrapper.class;
                case "bundlegetter" -> BundledGetterWrapper.class;
                case "bundlecreator" -> BundledCreatorWrapper.class;
                default -> throw new IllegalArgumentException(kind);
            };
            if (kind.startsWith("bundle")) {
                changed = BundledBean.class;
                if (kind.equals("bundlegetter")) {
                    assertEquals("{\"bean\":{\"value\":null}}", json(mapper, new BundledGetterWrapper()));
                    final Object contexts = cacheField(mapper, version == 2 ? "_serializerProvider" : "_serializationContexts");
                    final Object cache = cacheField(cacheField(contexts,
                        version == 2 ? "_serializerCache" : "_cache"), "_sharedMap");
                    cache.getClass().getMethod("clear").invoke(cache);
                } else {
                    BUNDLED.set(null);
                    mapper.getClass().getMethod("readValue", String.class, Class.class)
                        .invoke(mapper, "{\"bean\":{\"value\":\"bound\"}}", wrapper);
                    assertEquals("bound", BUNDLED.get().value, "Jackson must recognize the bundle");
                }
            } else if (kind.equals("interface")) {
                assertTrue(Contract.class.isInstance(new OverlappingBean()));
                assertTrue(Base.class.isAssignableFrom(OverlappingBean.class));
                assertFalse(Contract.class.isAssignableFrom(Base.class));
            }
            mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper, "{}", wrapper);
            clearNestedDeserializers(mapper, version);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(changed)), kind);
            assertFalse(guard(context).allowsAfterRedefinition(request(changed)), "post-check: " + kind);
            if (kind.startsWith("bundle")) {
                assertTrue(guard(context).allows(request(Other.class)), "final bundled value is provably disjoint");
            }
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void customPrefixBuilderInterfaceRetainsEvictedParameterDependency(final int version) throws Exception {
        final Object mapper = mapper(version);
        mapper.getClass().getMethod("readValue", String.class, Class.class)
            .invoke(mapper, "{\"bean\":{\"value\":\"bound\"}}", BuilderValue.class);
        assertEquals("bound", BUILDER_BEAN.get().value);
        clearNestedDeserializers(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(BuilderBean.class)));
            assertTrue(guard(context).allows(request(Other.class)), "final builder property is provably disjoint");
        }
    }

    @ParameterizedTest @CsvSource({"2,builder", "3,builder", "2,constructor", "2,converter", "3,converter",
        "2,contentConverter", "3,contentConverter"})
    void unresolvableBuilderOrConstructorDependencyFailsClosed(final int version, final String kind) throws Exception {
        final ClassLoader loader = new ClassLoader(JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader()) {
            @Override protected Class<?> findClass(final String name) throws ClassNotFoundException {
                if (!name.equals("UnresolvedValue")) { throw new ClassNotFoundException(name); }
                final var writer = new org.objectweb.asm.ClassWriter(0);
                writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_FINAL,
                    name, null, "java/lang/Object", null);
                if (!kind.equals("constructor")) {
                    final var annotation = writer.visitAnnotation("L" + (version == 2 ? "com/fasterxml/jackson" : "tools/jackson")
                        + "/databind/annotation/JsonDeserialize;", true);
                    annotation.visit(kind, org.objectweb.asm.Type.getObjectType("MissingDependency"));
                    annotation.visitEnd();
                } else {
                    final var constructor = writer.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "<init>",
                        "(LMissingParameter;)V", null, null);
                    final var annotation = constructor.visitAnnotation("Ljava/beans/ConstructorProperties;", true);
                    final var names = annotation.visitArray("value");
                    names.visit(null, "bean");
                    names.visitEnd();
                    annotation.visitEnd();
                    constructor.visitCode();
                    constructor.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
                    constructor.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                    constructor.visitInsn(org.objectweb.asm.Opcodes.RETURN);
                    constructor.visitMaxs(1, 2);
                    constructor.visitEnd();
                }
                writer.visitEnd();
                final byte[] bytes = writer.toByteArray();
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        final Class<?> value = loader.loadClass("UnresolvedValue");
        final Object mapper = mapper(version);
        if (version == 2) {
            ((com.fasterxml.jackson.databind.ObjectMapper) mapper).getSerializationConfig().findRootName(value);
        } else {
            final var jackson3 = (tools.jackson.databind.ObjectMapper) mapper;
            jackson3.serializationConfig().findRootName(jackson3._serializationContext(), value);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)), "unresolved " + kind);
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,builder", "3,builder", "2,constructor"})
    void roundFiveDependenciesRebuild(final int version, final String kind) throws Exception {
        roundFiveProbe(directory, version, kind);
    }

    static void roundFiveProbe(final Path directory, final int version, final String kind) throws Exception {
        final boolean builder = kind.equals("builder");
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path valueSource = root.resolve("LiveValue.java");
        final Path dependencySource = root.resolve(builder ? "LiveBuilder.java" : "LiveParameter.java");
        final String annotationPackage = version == 2 ? "com.fasterxml.jackson" : "tools.jackson";
        Files.writeString(valueSource, builder
            ? "@" + annotationPackage + ".databind.annotation.JsonDeserialize(builder=LiveBuilder.class) "
                + "public final class LiveValue { public static String added; }"
            : "public final class LiveValue { public static Object captured; "
                + "@java.beans.ConstructorProperties({\"bean\"}) public LiveValue(LiveParameter bean) { captured=bean; } }");
        final String initial = builder
            ? "@" + annotationPackage + ".databind.annotation.JsonPOJOBuilder public final class LiveBuilder { "
                + "public LiveBuilder withValue(String value) { return this; } "
                + "public LiveValue build() { return new LiveValue(); } }"
            : "public final class LiveParameter { public String value; }";
        Files.writeString(dependencySource, initial);
        try (var compiler = new IncrementalCompiler()) {
            final var compiled = compiler.compile(List.of(valueSource, dependencySource), output);
            assertTrue(compiled.success(), compiled.diagnostics().toString());
        }
        final List<URLClassLoader> loaders = new java.util.ArrayList<>();
        try (var context = new GenericApplicationContext()) {
            final var loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
                JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader());
            loaders.add(loader);
            final Class<?> value = loader.loadClass("LiveValue");
            final Class<?> dependency = loader.loadClass(builder ? "LiveBuilder" : "LiveParameter");
            final Object cached = version == 2 ? mapper(version) : tools.jackson.databind.json.JsonMapper.builder()
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
            final String before = builder ? "{\"value\":\"old\"}" : "{\"bean\":{\"value\":\"old\"}}";
            cached.getClass().getMethod("readValue", String.class, Class.class).invoke(cached, before, value);
            if (!builder) {
                assertEquals("old", dependency.getField("value").get(value.getField("captured").get(null)));
            }
            clearNestedDeserializers(cached, version);
            final var roots = (java.util.Map<?, ?>) cacheField(cached, "_rootDeserializers");
            final var entry = roots.entrySet().iterator().next();
            assertEquals(value, entry.getKey().getClass().getMethod("getRawClass").invoke(entry.getKey()));
            assertEquals(builder ? "BuilderBasedDeserializer" : "BeanDeserializer", entry.getValue().getClass().getSimpleName());
            context.getBeanFactory().registerSingleton("mapper", cached);
            context.refresh();
            assertFalse(guard(context).allows(request(dependency)), "cached value retains " + kind + " dependency");
            final var mutations = new AtomicInteger();
            final var rebuilds = new AtomicInteger();
            final ContextRebuildHandler rebuilder = ignored -> {
                try {
                    final var replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, loader.getParent());
                    loaders.add(replacement);
                    final Class<?> freshValue = replacement.loadClass("LiveValue");
                    final Object freshMapper = mapper(version);
                    freshMapper.getClass().getMethod("readValue", String.class, Class.class).invoke(freshMapper,
                        builder ? "{\"added\":\"new\"}" : "{\"bean\":{\"added\":\"new\"}}", freshValue);
                    assertEquals("new", builder ? freshValue.getField("added").get(null)
                        : replacement.loadClass("LiveParameter").getField("added").get(freshValue.getField("captured").get(null)));
                    rebuilds.incrementAndGet();
                    return RebuildOutcome.success(Duration.ZERO, "fresh mapper recognizes added property");
                } catch (final Exception failure) { throw new IllegalStateException(failure); }
            };
            final var config = new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10), loader)
                .withEnhancedRedefinitionPolicy(guard(context));
            try (var engine = new ReloadEngine(config, new ReloadListener() {}, Optional.of(rebuilder), Optional.empty(),
                Optional.empty(), () -> true, replacements -> {
                    mutations.incrementAndGet();
                    return com.triumphinteractive.reload.agent.CapabilityDetector.detect().enhancedRedefinitionSupported()
                        ? new RedefinitionService().redefine(replacements)
                        : RedefinitionResult.success(replacements.size(), Duration.ZERO);
                }, (name, ignored) -> Optional.ofNullable(name.equals(dependency.getName()) ? dependency : null),
                ReloadEngine.defaultFileOperations())) {
                Files.writeString(dependencySource, builder ? initial.replace("public LiveValue build()",
                    "public LiveBuilder withAdded(String added) { LiveValue.added=added; return this; } public LiveValue build()")
                    : initial.replace("public String value;", "public String value; public String added;"));
                final var result = engine.reloadNow(List.of(dependencySource));
                assertTrue(result.applied(), result::detail);
                assertEquals(ReloadTier.CONTEXT_REBUILD, result.tier(), result::detail);
                assertEquals(0, mutations.get());
                assertEquals(1, rebuilds.get());
                assertFalse(guard(context).allowsAfterRedefinition(request(dependency)), "post-check also follows dependency");
            }
            if (com.triumphinteractive.reload.agent.CapabilityDetector.detect().enhancedRedefinitionSupported()) {
                final var redefined = new RedefinitionService().redefine(java.util.Map.of(dependency,
                    Files.readAllBytes(output.resolve(dependency.getSimpleName() + ".class"))));
                assertTrue(redefined.success(), redefined::failureReason);
                final String after = builder ? "{\"added\":\"new\"}" : "{\"bean\":{\"added\":\"new\"}}";
                final var stale = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> cached.getClass()
                    .getMethod("readValue", String.class, Class.class).invoke(cached, after, value));
                assertEquals((version == 2 ? "com.fasterxml.jackson" : "tools.jackson")
                    + ".databind.exc.UnrecognizedPropertyException", stale.getCause().getClass().getName());
                final Object fresh = mapper(version);
                fresh.getClass().getMethod("readValue", String.class, Class.class).invoke(fresh, after, value);
            }
        } finally {
            for (final var loader : loaders) { loader.close(); }
        }
    }

    @ParameterizedTest @CsvSource({"2,converter", "3,converter", "2,contentConverter", "3,contentConverter"})
    void roundSixConverterInputSurvivesNestedCacheEviction(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final boolean content = kind.equals("contentConverter");
        mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper,
            content ? "{\"values\":[{\"value\":\"bound\"}]}" : "{\"value\":\"bound\"}",
            content ? ContentConvertedValue.class : ConvertedValue.class);
        clearNestedDeserializers(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(ConverterInput.class)), "retained converter input: " + kind);
            assertFalse(guard(context).allowsAfterRedefinition(request(ConverterInput.class)));
            assertTrue(guard(context).allows(request(Other.class)), "resolved final converter input is disjoint");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundSixUnresolvedConverterInputFailsClosed(final int version) throws Exception {
        final Object mapper = mapper(version);
        if (version == 2) {
            ((com.fasterxml.jackson.databind.ObjectMapper) mapper).getSerializationConfig().findRootName(UnresolvedConvertedValue.class);
        } else {
            final var jackson3 = (tools.jackson.databind.ObjectMapper) mapper;
            jackson3.serializationConfig().findRootName(jackson3._serializationContext(), UnresolvedConvertedValue.class);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)), "erased converter input cannot prove disjointness");
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @Test
    void roundSixImplicitCreatorInputSurvivesNestedCacheEviction() throws Exception {
        final var mapper = tools.jackson.databind.json.JsonMapper.builder()
            .constructorDetector(tools.jackson.databind.cfg.ConstructorDetector.USE_PROPERTIES_BASED).build();
        final Path source = directory.resolve("ImplicitCreatorValue.java");
        Files.writeString(source, "public final class ImplicitCreatorValue { public static String captured; "
            + "public static final class Input { public String value; } "
            + "public ImplicitCreatorValue(Input bean) { captured=bean.value; } }");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-parameters",
            "-classpath", System.getProperty("triumph.testClasspath"), "-d", directory.toString(), source.toString()));
        try (var loader = new URLClassLoader(new java.net.URL[] {directory.toUri().toURL()}, getClass().getClassLoader());
             var context = new GenericApplicationContext()) {
            final Class<?> value = loader.loadClass("ImplicitCreatorValue");
            final Class<?> input = loader.loadClass("ImplicitCreatorValue$Input");
            mapper.readValue("{\"bean\":{\"value\":\"bound\"}}", value);
            assertEquals("bound", value.getField("captured").get(null), "unannotated constructor must be selected");
            clearNestedDeserializers(mapper, 3);
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(input)), "retained implicit creator input");
            assertFalse(guard(context).allowsAfterRedefinition(request(input)));
            assertTrue(guard(context).allows(request(Other.class)), "unrelated final constructor input");
        }
    }

    @ParameterizedTest @CsvSource({"2,prefix", "3,prefix", "2,subclass", "3,subclass", "2,empty", "3,empty"})
    void roundSixCustomAccessorNamingFailsClosed(final int version, final String kind) throws Exception {
        final Object mapper;
        if (version == 2) {
            final var provider = kind.equals("subclass")
                ? new com.fasterxml.jackson.databind.introspect.DefaultAccessorNamingStrategy.Provider() { }
                : new com.fasterxml.jackson.databind.introspect.DefaultAccessorNamingStrategy.Provider().withSetterPrefix("accept");
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().accessorNaming(provider).build();
        } else {
            final var provider = kind.equals("subclass")
                ? new tools.jackson.databind.introspect.DefaultAccessorNamingStrategy.Provider() { }
                : new tools.jackson.databind.introspect.DefaultAccessorNamingStrategy.Provider().withSetterPrefix("accept");
            mapper = tools.jackson.databind.json.JsonMapper.builder().accessorNaming(provider).build();
        }
        if (kind.equals("prefix")) {
            CREATOR_INPUT.set(null);
            mapper.getClass().getMethod("readValue", String.class, Class.class)
                .invoke(mapper, "{\"bean\":{\"value\":\"bound\"}}", CustomNamingValue.class);
            assertEquals("bound", CREATOR_INPUT.get().value, "custom setter must be selected");
            clearNestedDeserializers(mapper, version);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(ConverterInput.class)), "custom accessor naming: " + kind);
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,converter", "3,converter", "2,contentConverter", "3,contentConverter"})
    void roundSevenSerializationOutputSurvivesNestedCacheEviction(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final Object value = kind.equals("converter") ? new SerializedValue() : new ContentSerializedValue();
        assertEquals(kind.equals("converter") ? "{\"value\":null}" : "{\"values\":[{\"value\":null}]}", json(mapper, value));
        final Object contexts = cacheField(mapper, version == 2 ? "_serializerProvider" : "_serializationContexts");
        final Object cache = cacheField(cacheField(contexts, version == 2 ? "_serializerCache" : "_cache"), "_sharedMap");
        final var retained = new java.util.HashMap<Object, Object>();
        cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
            (java.util.function.BiConsumer<Object, Object>) (key, codec) -> {
                try {
                    final Object raw = cacheField(key, "_class");
                    final Object type = cacheField(key, "_type");
                    if (raw == value.getClass() || type != null && type.getClass()
                        .getMethod("getRawClass").invoke(type) == value.getClass()) {
                        retained.put(key, codec);
                    }
                } catch (final Exception failure) { throw new IllegalStateException(failure); }
            });
        assertFalse(retained.isEmpty(), "root serializer must remain cached");
        cache.getClass().getMethod("clear").invoke(cache);
        for (final var entry : retained.entrySet()) {
            cache.getClass().getMethod("put", Object.class, Object.class).invoke(cache, entry.getKey(), entry.getValue());
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(ConverterInput.class)), "retained serialization output: " + kind);
            assertFalse(guard(context).allowsAfterRedefinition(request(ConverterInput.class)));
            assertTrue(guard(context).allows(request(Other.class)), "resolved final output is disjoint");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundSevenUnresolvedSerializationOutputFailsClosed(final int version) throws Exception {
        final Object mapper = mapper(version);
        if (version == 2) {
            ((com.fasterxml.jackson.databind.ObjectMapper) mapper).getSerializationConfig().findRootName(UnresolvedSerializedValue.class);
        } else {
            final var jackson3 = (tools.jackson.databind.ObjectMapper) mapper;
            jackson3.serializationConfig().findRootName(jackson3._serializationContext(), UnresolvedSerializedValue.class);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)), "erased serialization output");
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,custom", "3,custom", "2,pair", "3,pair", "2,empty", "3,empty",
        "2,defaults", "3,defaults", "2,null", "3,null"})
    void roundSevenAnnotationIntrospectorsFailClosed(final int version, final String kind) throws Exception {
        final Object mapper;
        if (version == 2) {
            final var defaults = new com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector();
            final var custom = new com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector() {
                @Override public com.fasterxml.jackson.databind.PropertyName findNameForDeserialization(
                    final com.fasterxml.jackson.databind.introspect.Annotated member) {
                    return member.getName().equals("acceptBean") ? com.fasterxml.jackson.databind.PropertyName.construct("bean")
                        : super.findNameForDeserialization(member);
                }
            };
            final var pair = new com.fasterxml.jackson.databind.introspect.AnnotationIntrospectorPair(defaults,
                new com.fasterxml.jackson.databind.introspect.AnnotationIntrospectorPair(defaults, kind.equals("defaults") ? defaults : custom));
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder()
                .annotationIntrospector(kind.equals("pair") || kind.equals("defaults") ? pair : custom).build();
        } else {
            final var defaults = new tools.jackson.databind.introspect.JacksonAnnotationIntrospector();
            final var custom = new tools.jackson.databind.introspect.JacksonAnnotationIntrospector() {
                @Override public tools.jackson.databind.PropertyName findNameForDeserialization(
                    final tools.jackson.databind.cfg.MapperConfig<?> config, final tools.jackson.databind.introspect.Annotated member) {
                    return member.getName().equals("acceptBean") ? tools.jackson.databind.PropertyName.construct("bean")
                        : super.findNameForDeserialization(config, member);
                }
            };
            final var pair = new tools.jackson.databind.introspect.AnnotationIntrospectorPair(defaults,
                new tools.jackson.databind.introspect.AnnotationIntrospectorPair(defaults, kind.equals("defaults") ? defaults : custom));
            mapper = tools.jackson.databind.json.JsonMapper.builder()
                .annotationIntrospector(kind.equals("pair") || kind.equals("defaults") ? pair : custom).build();
        }
        if (kind.equals("custom") || kind.equals("pair")) {
            CREATOR_INPUT.set(null);
            mapper.getClass().getMethod("readValue", String.class, Class.class)
                .invoke(mapper, "{\"bean\":{\"value\":\"bound\"}}", CustomNamingValue.class);
            assertEquals("bound", CREATOR_INPUT.get().value, "introspector exposes an unannotated setter with default naming");
            clearNestedDeserializers(mapper, version);
        } else if (kind.equals("null")) {
            for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
                final Object base = cacheField(cacheField(mapper, config), "_base");
                final var field = base.getClass().getDeclaredField("_annotationIntrospector");
                field.setAccessible(true);
                field.set(base, null);
            }
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertEquals(kind.equals("defaults"), guard(context).allows(request(ConverterInput.class)), kind);
            assertEquals(kind.equals("defaults"), guard(context).allowsAfterRedefinition(request(Other.class)), kind);
        }
    }

    private static final class RetainingHandler3 extends tools.jackson.databind.cfg.HandlerInstantiator {
        private final Object serializer;
        private final AtomicInteger calls = new AtomicInteger();
        RetainingHandler3(final Object serializer) { this.serializer = serializer; }
        private AssertionError executed() {
            calls.incrementAndGet();
            return new AssertionError("inspection must not execute handler");
        }
        @Override public tools.jackson.databind.ValueSerializer<?> serializerInstance(
            final tools.jackson.databind.SerializationConfig config,
            final tools.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) { throw executed(); }
        @Override public tools.jackson.databind.ValueDeserializer<?> deserializerInstance(
            final tools.jackson.databind.DeserializationConfig config,
            final tools.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) { throw executed(); }
        @Override public tools.jackson.databind.KeyDeserializer keyDeserializerInstance(
            final tools.jackson.databind.DeserializationConfig config,
            final tools.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) { throw executed(); }
        @Override public tools.jackson.databind.jsontype.TypeResolverBuilder<?> typeResolverBuilderInstance(
            final tools.jackson.databind.cfg.MapperConfig<?> config,
            final tools.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) { throw executed(); }
        @Override public tools.jackson.databind.jsontype.TypeIdResolver typeIdResolverInstance(
            final tools.jackson.databind.cfg.MapperConfig<?> config,
            final tools.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) { throw executed(); }
    }

    @ParameterizedTest @ValueSource(strings = {"handlerSerialization-3", "handlerDeserialization-3",
        "nullValue-3", "nullKey-3", "moduleSerializer-2", "moduleSerializer-3",
        "moduleKeySerializer-2", "moduleKeySerializer-3", "moduleDeserializer-2", "moduleDeserializer-3",
        "moduleNullValue-3", "moduleNullKey-3"})
    void roundSeventeenRetainedConfigurationVetoes(final String scenario) throws Exception {
        roundSeventeenProbe(scenario, false);
    }

    @SuppressWarnings("unchecked")
    static void roundSeventeenProbe(final String scenario, final boolean mutate) throws Exception {
        final String kind = scenario.split("-")[0];
        final int version = Integer.parseInt(scenario.split("-")[1]);
        final Object source = mapper(version);
        final Object codec;
        if (kind.equals("moduleDeserializer")) {
            source.getClass().getMethod("readValue", String.class, Class.class)
                .invoke(source, "{\"value\":\"old\"}", PrebuiltComponent.class);
            codec = ((java.util.Map<?, ?>) cacheField(source, "_rootDeserializers")).values().iterator().next();
        } else {
            assertEquals("{\"value\":\"old\"}", json(source, new PrebuiltComponent()));
            final Object contexts = cacheField(source, version == 2 ? "_serializerProvider" : "_serializationContexts");
            final Object cache = cacheField(cacheField(contexts, version == 2 ? "_serializerCache" : "_cache"), "_sharedMap");
            final var retained = new AtomicReference<Object>();
            cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
                (java.util.function.BiConsumer<Object, Object>) (key, value) -> {
                    try {
                        final Object raw = cacheField(key, "_class");
                        final Object type = cacheField(key, "_type");
                        if (raw == PrebuiltComponent.class || type != null
                            && type.getClass().getMethod("getRawClass").invoke(type) == PrebuiltComponent.class) {
                            retained.set(value);
                        }
                    } catch (final Exception failure) { throw new IllegalStateException(failure); }
                });
            codec = java.util.Objects.requireNonNull(retained.get(), "prebuilt BeanSerializer");
        }
        final Object module;
        if (version == 2) {
            final var registration = new com.fasterxml.jackson.databind.module.SimpleModule();
            if (kind.equals("moduleDeserializer")) {
                registration.addDeserializer(PrebuiltComponent.class, (com.fasterxml.jackson.databind.JsonDeserializer<PrebuiltComponent>) codec);
            } else if (kind.equals("moduleKeySerializer")) {
                registration.addKeySerializer(PrebuiltComponent.class, (com.fasterxml.jackson.databind.JsonSerializer<PrebuiltComponent>) codec);
            } else {
                registration.addSerializer(PrebuiltComponent.class, (com.fasterxml.jackson.databind.JsonSerializer<PrebuiltComponent>) codec);
            }
            module = registration;
        } else {
            final var registration = new tools.jackson.databind.module.SimpleModule();
            switch (kind) {
                case "moduleDeserializer" -> registration.addDeserializer(PrebuiltComponent.class,
                    (tools.jackson.databind.ValueDeserializer<PrebuiltComponent>) codec);
                case "moduleKeySerializer" -> registration.addKeySerializer(PrebuiltComponent.class,
                    (tools.jackson.databind.ValueSerializer<PrebuiltComponent>) codec);
                case "nullValue", "moduleNullValue" -> registration.setDefaultNullValueSerializer((tools.jackson.databind.ValueSerializer<?>) codec);
                case "nullKey", "moduleNullKey" -> registration.setDefaultNullKeySerializer((tools.jackson.databind.ValueSerializer<?>) codec);
                default -> registration.addSerializer(PrebuiltComponent.class, (tools.jackson.databind.ValueSerializer<PrebuiltComponent>) codec);
            }
            module = registration;
        }
        final var handler = new RetainingHandler3(codec);
        final Object mapper;
        if (kind.startsWith("handler")) {
            mapper = mapper(3);
            final Object configuration = cacheField(mapper, kind.equals("handlerSerialization")
                ? "_serializationConfig" : "_deserializationConfig");
            final var base = cacheField(configuration, "_base");
            setCacheField(configuration, "_base", base.getClass().getMethod("with",
                tools.jackson.databind.cfg.HandlerInstantiator.class).invoke(base, handler));
            assertSame(codec, handler.serializer);
        } else if (kind.startsWith("module")) {
            mapper = null;
        } else {
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule((tools.jackson.databind.JacksonModule) module).build();
        }
        if (source instanceof com.fasterxml.jackson.databind.ObjectMapper jackson2) {
            jackson2.getSerializerProvider().flushCachedSerializers();
        } else {
            ((tools.jackson.databind.ObjectMapper) source).clearCaches();
        }
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    final var getter = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded", "()Ljava/lang/String;", null, null);
                    getter.visitCode();
                    getter.visitLdcInsn("new");
                    getter.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    getter.visitMaxs(1, 1);
                    getter.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        final AtomicInteger creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", mapper == null ? module : mapper);
            if (mapper != null) {
                final Object serialization = cacheField(mapper, "_serializationContexts");
                final Object cache = cacheField(cacheField(serialization, "_cache"), "_sharedMap");
                final AtomicInteger entries = new AtomicInteger();
                cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
                    (java.util.function.BiConsumer<Object, Object>) (key, value) -> entries.incrementAndGet());
                assertEquals(0, entries.get(), "fixture mapper must have empty serializer caches");
            }
            if (mapper == null) {
                context.registerBean("lazyMapper", Object.class, () -> {
                    creations.incrementAndGet();
                    return version == 2 ? com.fasterxml.jackson.databind.json.JsonMapper.builder()
                        .addModule((com.fasterxml.jackson.databind.Module) module).build()
                        : tools.jackson.databind.json.JsonMapper.builder().addModule((tools.jackson.databind.JacksonModule) module).build();
                }, definition -> definition.setLazyInit(true));
            }
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, creations.get(), "inspection must not create the lazy mapper");
            assertEquals(0, handler.calls.get(), "inspection must not execute handlers");
            if (kind.equals("nullValue") || kind.equals("nullKey")) {
                assertTrue(policy.allows(request(Other.class)), "readable final null codec permits disjoint changes");
            }
            assertAll(() -> assertFalse(before, scenario + " retains prebuilt codec with empty mapper caches"),
                () -> assertFalse(after, scenario + " post-check must veto retained state"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"nullValue", "nullKey"})
    void roundSeventeenOpaqueNullSerializersVetoWithoutExecution(final String kind) throws Exception {
        final var codec = new tools.jackson.databind.ValueSerializer<Object>() {
            @Override public void serialize(final Object value, final tools.jackson.core.JsonGenerator generator,
                final tools.jackson.databind.SerializationContext context) { throw new AssertionError("codec executed"); }
        };
        final var module = new tools.jackson.databind.module.SimpleModule();
        if (kind.equals("nullValue")) { module.setDefaultNullValueSerializer(codec); }
        else { module.setDefaultNullKeySerializer(codec); }
        final var mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)));
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundSeventeenEmptyStandaloneModulesRemainEligible(final int version) throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("module", version == 2
                ? new com.fasterxml.jackson.databind.module.SimpleModule() : new tools.jackson.databind.module.SimpleModule());
            context.refresh();
            assertTrue(guard(context).allows(request(Other.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"moduleSerializer", "moduleDeserializer", "typeModifier", "resolver"})
    void roundEighteenRetainedConfigurationVetoes(final String kind) throws Exception {
        roundEighteenProbe(kind, false);
    }

    static void roundEighteenProbe(final String kind, final boolean mutate) throws Exception {
        final var source = new com.fasterxml.jackson.databind.ObjectMapper();
        source.readValue("{\"value\":\"old\"}", PrebuiltComponent.class);
        @SuppressWarnings("unchecked")
        final var deserializer = (com.fasterxml.jackson.databind.JsonDeserializer<PrebuiltComponent>)
            ((java.util.Map<?, ?>) cacheField(source, "_rootDeserializers")).values().iterator().next();
        final var serializer = source.getSerializerProviderInstance().findValueSerializer(PrebuiltComponent.class);
        source.getSerializerProvider().flushCachedSerializers();
        ((java.util.Map<?, ?>) cacheField(source, "_rootDeserializers")).clear();
        ((com.fasterxml.jackson.databind.deser.DefaultDeserializationContext) cacheField(source, "_deserializationContext"))
            .flushCachedDeserializers();
        final var calls = new AtomicInteger();
        final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        switch (kind) {
            case "moduleSerializer" -> module.setSerializerModifier(new com.fasterxml.jackson.databind.ser.BeanSerializerModifier() {
                @Override public com.fasterxml.jackson.databind.JsonSerializer<?> modifySerializer(
                    final com.fasterxml.jackson.databind.SerializationConfig config,
                    final com.fasterxml.jackson.databind.BeanDescription bean,
                    final com.fasterxml.jackson.databind.JsonSerializer<?> original) {
                    calls.incrementAndGet();
                    return bean.getBeanClass() == PrebuiltComponent.class ? serializer : original;
                }
            });
            case "moduleDeserializer" -> module.setDeserializerModifier(new com.fasterxml.jackson.databind.deser.BeanDeserializerModifier() {
                @Override public com.fasterxml.jackson.databind.JsonDeserializer<?> modifyDeserializer(
                    final com.fasterxml.jackson.databind.DeserializationConfig config,
                    final com.fasterxml.jackson.databind.BeanDescription bean,
                    final com.fasterxml.jackson.databind.JsonDeserializer<?> original) {
                    calls.incrementAndGet();
                    return bean.getBeanClass() == PrebuiltComponent.class ? deserializer : original;
                }
            });
            case "typeModifier" -> mapper.setTypeFactory(mapper.getTypeFactory().withModifier(
                new com.fasterxml.jackson.databind.type.TypeModifier() {
                    @Override public com.fasterxml.jackson.databind.JavaType modifyType(
                        final com.fasterxml.jackson.databind.JavaType type, final java.lang.reflect.Type original,
                        final com.fasterxml.jackson.databind.type.TypeBindings bindings,
                        final com.fasterxml.jackson.databind.type.TypeFactory factory) {
                        calls.incrementAndGet();
                        return type.hasRawClass(PrebuiltComponent.class) ? type.withValueHandler(deserializer) : type;
                    }
                }));
            case "resolver" -> setCacheField(mapper, "_deserializationContext",
                ((com.fasterxml.jackson.databind.deser.DefaultDeserializationContext) mapper.getDeserializationContext())
                .with(mapper.getDeserializationContext().getFactory()
                .withAbstractTypeResolver(new com.fasterxml.jackson.databind.AbstractTypeResolver() {
                    @Override public com.fasterxml.jackson.databind.JavaType findTypeMapping(
                        final com.fasterxml.jackson.databind.DeserializationConfig config,
                        final com.fasterxml.jackson.databind.JavaType type) {
                        calls.incrementAndGet();
                        return type.hasRawClass(List.class) ? config.getTypeFactory()
                            .constructCollectionType(java.util.ArrayList.class, PrebuiltComponent.class)
                            .withContentValueHandler(deserializer) : null;
                    }
                })));
            default -> throw new IllegalArgumentException(kind);
        }
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        final var creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", kind.startsWith("module") ? module : mapper);
            context.registerBean("lazyMapper", Object.class, () -> {
                creations.incrementAndGet();
                return new com.fasterxml.jackson.databind.ObjectMapper().registerModule(module);
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection must not execute modifiers or resolvers");
            assertEquals(0, creations.get(), "inspection must not create lazy mapper");
            assertTrue(((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).isEmpty());
            assertAll(() -> assertFalse(before, kind + " retains prebuilt codec outside mapper caches"),
                () -> assertFalse(after, kind + " post-check must veto retained state"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"mapper", "_serializationConfig", "_deserializationConfig"})
    void roundEighteenUnknownTypeFactoryVetoesWithoutExecution(final String owner) throws Exception {
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final var factory = new com.fasterxml.jackson.databind.type.TypeFactory(
            new com.fasterxml.jackson.databind.util.LRUMap<Object, com.fasterxml.jackson.databind.JavaType>(16, 100)) {
            private static final long serialVersionUID = 1L;
            @Override public com.fasterxml.jackson.databind.JavaType constructType(final java.lang.reflect.Type type) {
                throw new AssertionError("inspection must not execute unknown type factory");
            }
        };
        if (owner.equals("mapper")) { setCacheField(mapper, "_typeFactory", factory); }
        else { setCacheField(cacheField(cacheField(mapper, owner), "_base"), "_typeFactory", factory); }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)));
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"resolver-3", "problemHandler-2", "problemHandler-3"})
    void roundNineteenRetainedDeserializationConfigurationVetoes(final String scenario) throws Exception {
        roundNineteenProbe(scenario, false);
    }

    static void roundNineteenProbe(final String scenario, final boolean mutate) throws Exception {
        final var calls = new AtomicInteger();
        final Object mapper;
        final Object retainedReader;
        if (scenario.endsWith("2")) {
            final var source = new com.fasterxml.jackson.databind.ObjectMapper()
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
            final var reader = source.readerFor(PrebuiltComponent.class);
            retainedReader = reader;
            mapper = new com.fasterxml.jackson.databind.ObjectMapper().addHandler(
                new com.fasterxml.jackson.databind.deser.DeserializationProblemHandler() {
                    private final com.fasterxml.jackson.databind.ObjectReader nestedReader = reader;
                    @Override public boolean handleUnknownProperty(final com.fasterxml.jackson.databind.DeserializationContext context,
                        final com.fasterxml.jackson.core.JsonParser parser,
                        final com.fasterxml.jackson.databind.JsonDeserializer<?> deserializer,
                        final Object bean, final String name) {
                        calls.incrementAndGet();
                        throw new AssertionError("inspection must not execute problem handler retaining " + nestedReader);
                    }
                });
        } else {
            final var source = tools.jackson.databind.json.JsonMapper.builder()
                .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
            final var reader = source.readerFor(PrebuiltComponent.class);
            retainedReader = reader;
            final var builder = tools.jackson.databind.json.JsonMapper.builder();
            if (scenario.startsWith("resolver")) {
                final var deserializer = (tools.jackson.databind.ValueDeserializer<?>) cacheField(reader, "_rootDeserializer");
                assertNotNull(deserializer, "fixture reader must prefetch a deserializer");
                builder.addAbstractTypeResolver(new tools.jackson.databind.AbstractTypeResolver() {
                    @Override public tools.jackson.databind.JavaType findTypeMapping(
                        final tools.jackson.databind.DeserializationConfig config, final tools.jackson.databind.JavaType type) {
                        calls.incrementAndGet();
                        return type.hasRawClass(List.class) ? config.getTypeFactory()
                            .constructCollectionType(java.util.ArrayList.class, PrebuiltComponent.class)
                            .withContentValueHandler(deserializer) : null;
                    }
                });
            } else {
                builder.addHandler(new tools.jackson.databind.deser.DeserializationProblemHandler() {
                    private final tools.jackson.databind.ObjectReader nestedReader = reader;
                    @Override public boolean handleUnknownProperty(final tools.jackson.databind.DeserializationContext context,
                        final tools.jackson.core.JsonParser parser, final tools.jackson.databind.ValueDeserializer<?> deserializer,
                        final Object bean, final String name) {
                        calls.incrementAndGet();
                        throw new AssertionError("inspection must not execute problem handler retaining " + nestedReader);
                    }
                });
            }
            mapper = builder.build();
        }
        assertNotNull(cacheField(retainedReader, "_rootDeserializer"), "fixture must retain a prefetched deserializer");
        assertTrue(((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).isEmpty());
        final Object contexts = cacheField(mapper, scenario.endsWith("2") ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        final var entries = new AtomicInteger();
        cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
            (java.util.function.BiConsumer<Object, Object>) (key, value) -> entries.incrementAndGet());
        assertEquals(0, entries.get(), "guarded mapper must have empty deserializer caches");
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection must not execute handlers or resolvers");
            if (mutate) {
                // Read the retained reader directly, never execute its owning handler or resolver.
                final String json = "{\"value\":\"old\",\"added\":\"new\"}";
                final Object stale = retainedReader instanceof com.fasterxml.jackson.databind.ObjectReader reader
                    ? reader.readValue(json) : ((tools.jackson.databind.ObjectReader) retainedReader).readValue(json);
                final Object fresh = scenario.endsWith("2")
                    ? new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, PrebuiltComponent.class)
                    : tools.jackson.databind.json.JsonMapper.builder().build().readValue(json, PrebuiltComponent.class);
                assertNull(PrebuiltComponent.class.getField("added").get(stale), "retained reader ignores new field");
                assertEquals("new", PrebuiltComponent.class.getField("added").get(fresh));
                assertEquals(0, calls.get(), "stale-reader proof must not execute handlers or resolvers");
            }
            assertAll(() -> assertFalse(before, scenario + " retains deserialization state with empty mapper caches"),
                () -> assertFalse(after, scenario + " post-check must veto retained state"));
        }
    }

    @ParameterizedTest @CsvSource({"2,component", "2,mixin", "3,component", "3,mixin"})
    @SuppressWarnings("removal")
    void roundTwentyBootModulesAllowOnlyEmptyDefaults(final int version, final String kind) throws Exception {
        final Object module = version == 2
            ? kind.equals("component") ? new org.springframework.boot.jackson2.JsonComponentModule()
                : new org.springframework.boot.jackson2.JsonMixinModule()
            : kind.equals("component") ? new org.springframework.boot.jackson.JacksonComponentModule()
                : new org.springframework.boot.jackson.JacksonMixinModule();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("module", module);
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(request(Other.class)), "empty Boot module must remain eligible"),
                () -> assertTrue(policy.allowsAfterRedefinition(request(Other.class))));
            final String prefix = version == 2 ? "com.fasterxml.jackson" : "tools.jackson";
            for (final String slot : List.of("_serializers", "_deserializers", "_serializerModifier", "_deserializerModifier")) {
                final String implementation = switch (slot) {
                    case "_serializers" -> ".module.SimpleSerializers";
                    case "_deserializers" -> ".module.SimpleDeserializers";
                    case "_serializerModifier" -> ".ser.BeanSerializerModifier";
                    case "_deserializerModifier" -> ".deser.BeanDeserializerModifier";
                    default -> throw new AssertionError(slot);
                };
                final Object state = slot.equals("_serializerModifier")
                    ? version == 2 ? new com.fasterxml.jackson.databind.ser.BeanSerializerModifier() { }
                        : new tools.jackson.databind.ser.ValueSerializerModifier() { }
                    : slot.equals("_deserializerModifier")
                        ? version == 2 ? new com.fasterxml.jackson.databind.deser.BeanDeserializerModifier() { }
                            : new tools.jackson.databind.deser.ValueDeserializerModifier() { }
                        : Class.forName(prefix + ".databind" + implementation).getConstructor().newInstance();
                setCacheField(module, slot, state);
                assertFalse(policy.allows(request(Other.class)), slot + " must veto");
                assertFalse(policy.allowsAfterRedefinition(request(Other.class)), slot + " post-check must veto");
                setCacheField(module, slot, null);
            }
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    @SuppressWarnings("removal")
    void roundTwentyStandardSpringHandlerRemainsEligible(final int version, final String config) throws Exception {
        try (var context = new GenericApplicationContext()) {
            final Object handler;
            if (version == 2) {
                handler = new org.springframework.http.converter.json.SpringHandlerInstantiator(context.getBeanFactory());
            } else {
                final var constructor = Class.forName("org.springframework.boot.jackson.autoconfigure.SpringBeanHandlerInstantiator")
                    .getDeclaredConstructor(org.springframework.beans.factory.config.AutowireCapableBeanFactory.class);
                constructor.setAccessible(true);
                handler = constructor.newInstance(context.getBeanFactory());
            }
            final Object mapper = version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper()
                : tools.jackson.databind.json.JsonMapper.builder().build();
            configureHandlerInstantiator(mapper, version, config, handler);
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(Other.class)), "standard Spring handler retains no codec");
            assertTrue(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    public static final class NamingDto { public int value = 1; }
    @org.springframework.stereotype.Component
    public static final class FieldNaming2 extends com.fasterxml.jackson.databind.PropertyNamingStrategy {
        private static final long serialVersionUID = 1L;
        @Override public String nameForField(final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config,
            final com.fasterxml.jackson.databind.introspect.AnnotatedField field, final String name) {
            return renamedField(getClass());
        }
    }
    @org.springframework.stereotype.Component
    public static final class FieldNaming3 extends tools.jackson.databind.PropertyNamingStrategy {
        private static final long serialVersionUID = 1L;
        @Override public String nameForField(final tools.jackson.databind.cfg.MapperConfig<?> config,
            final tools.jackson.databind.introspect.AnnotatedField field, final String name) {
            return renamedField(getClass());
        }
    }
    private static String renamedField(final Class<?> strategy) {
        try { strategy.getDeclaredField("added"); return "newName"; }
        catch (final NoSuchFieldException absent) { return "oldName"; }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundTwentyPropertyNamingStrategyVetoes(final int version) throws Exception {
        roundTwentyNamingProbe(version, false);
    }

    static void roundTwentyNamingProbe(final int version, final boolean mutate) throws Exception {
        final Class<?> strategy = version == 2 ? FieldNaming2.class : FieldNaming3.class;
        final Object mapper = version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper().setPropertyNamingStrategy(new FieldNaming2())
            : tools.jackson.databind.json.JsonMapper.builder().propertyNamingStrategy(new FieldNaming3()).build();
        final var write = mapper.getClass().getMethod("writeValueAsString", Object.class);
        assertEquals("{\"oldName\":1}", write.invoke(mapper, new NamingDto()));
        final byte[] changedBytes;
        try (var resource = strategy.getResourceAsStream("/" + strategy.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "I", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = request(strategy);
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(strategy, changedBytes));
                assertEquals("{\"oldName\":1}", write.invoke(mapper, new NamingDto()), "cached DTO keeps the old property name");
                final Object rebuilt = version == 2
                    ? new com.fasterxml.jackson.databind.ObjectMapper().setPropertyNamingStrategy(new FieldNaming2())
                    : tools.jackson.databind.json.JsonMapper.builder().propertyNamingStrategy(new FieldNaming3()).build();
                assertEquals("{\"newName\":1}", write.invoke(rebuilt, new NamingDto()), "rebuilt mapper uses the new property name");
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "configured naming strategy must veto before mutation"),
                () -> assertFalse(after, "configured naming strategy post-check must veto"));
        }
    }

    public static final class InclusionValue {
        @com.fasterxml.jackson.annotation.JsonInclude(value = com.fasterxml.jackson.annotation.JsonInclude.Include.CUSTOM,
            valueFilter = RetainingInclusionFilter.class)
        public String value = "visible";
    }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    public static final class ScalarInclusionDefaults {
        public String text = "default";
        public boolean flag = true;
        public byte octet = 1;
        public short small = 2;
        public int integer = 3;
        public long large = 4;
        public float single = 5;
        public double decimal = 6;
        public char character = 'x';
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        public String empty = "";
    }

    public static final class RetainingInclusionFilter {
        private final com.fasterxml.jackson.databind.ObjectWriter retained = new com.fasterxml.jackson.databind.ObjectMapper()
            .writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        @Override public boolean equals(final Object value) {
            calls.incrementAndGet();
            try { return retained.writeValueAsString(new PrebuiltComponent()).contains("added"); }
            catch (final com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalStateException(failure); }
        }
        @Override public int hashCode() { return System.identityHashCode(this); }
    }

    public static final class TypeWrappedValue { public int value = 1; }

    private static final class RetainingTypeIdResolver extends com.fasterxml.jackson.databind.jsontype.impl.TypeIdResolverBase {
        private final com.fasterxml.jackson.databind.ObjectWriter retained = new com.fasterxml.jackson.databind.ObjectMapper()
            .writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        @Override public String idFromValue(final Object value) {
            calls.incrementAndGet();
            try { return retained.writeValueAsString(new PrebuiltComponent()); }
            catch (final com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalStateException(failure); }
        }
        @Override public String idFromValueAndType(final Object value, final Class<?> type) { return idFromValue(value); }
        @Override public com.fasterxml.jackson.annotation.JsonTypeInfo.Id getMechanism() {
            throw new AssertionError("resolver metadata must not execute");
        }
    }

    private static final class RetainingPrettyPrinter extends com.fasterxml.jackson.core.util.DefaultPrettyPrinter {
        private static final long serialVersionUID = 1L;
        private final com.fasterxml.jackson.databind.ObjectWriter retained = new com.fasterxml.jackson.databind.ObjectMapper()
            .writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        @Override public RetainingPrettyPrinter createInstance() { calls.incrementAndGet(); return this; }
        @Override public void writeStartObject(final com.fasterxml.jackson.core.JsonGenerator generator) throws java.io.IOException {
            calls.incrementAndGet();
            generator.writeRaw("{\"retained\":" + retained.writeValueAsString(new PrebuiltComponent()) + ",");
        }
    }

    private static final class RetainingIndenter2 implements com.fasterxml.jackson.core.util.DefaultPrettyPrinter.Indenter {
        private final Object writer;
        private final AtomicInteger calls;
        private final boolean array;
        RetainingIndenter2(final Object writer, final AtomicInteger calls, final boolean array) {
            this.writer = writer; this.calls = calls; this.array = array;
        }
        @Override public boolean isInline() { calls.incrementAndGet(); return false; }
        @Override public void writeIndentation(final com.fasterxml.jackson.core.JsonGenerator generator, final int level)
            throws java.io.IOException {
            calls.incrementAndGet();
            if (level == 1) {
                try { generator.writeRaw((array ? "" : "\"retained\":") + json(writer, new PrebuiltComponent()) + ","); }
                catch (final Exception failure) { throw new java.io.IOException(failure); }
            }
        }
        @Override public boolean equals(final Object other) { throw new AssertionError("indenter equals"); }
        @Override public int hashCode() { return System.identityHashCode(this); }
    }

    private static final class RetainingIndenter3 implements tools.jackson.core.util.DefaultPrettyPrinter.Indenter {
        private final Object writer;
        private final AtomicInteger calls;
        private final boolean array;
        RetainingIndenter3(final Object writer, final AtomicInteger calls, final boolean array) {
            this.writer = writer; this.calls = calls; this.array = array;
        }
        @Override public boolean isInline() { calls.incrementAndGet(); return false; }
        @Override public void writeIndentation(final tools.jackson.core.JsonGenerator generator, final int level) {
            calls.incrementAndGet();
            if (level == 1) {
                try { generator.writeRaw((array ? "" : "\"retained\":") + json(writer, new PrebuiltComponent()) + ","); }
                catch (final Exception failure) { throw new IllegalStateException(failure); }
            }
        }
        @Override public boolean equals(final Object other) { throw new AssertionError("indenter equals"); }
        @Override public int hashCode() { return System.identityHashCode(this); }
    }

    private static final class RetainingTypeDeserializer2 extends com.fasterxml.jackson.databind.jsontype.impl.AsPropertyTypeDeserializer {
        private static final long serialVersionUID = 1L;
        private final transient Object writer;
        RetainingTypeDeserializer2(final Object writer) {
            super(new com.fasterxml.jackson.databind.ObjectMapper().constructType(TypeWrappedValue.class), null, "@type", false,
                null, com.fasterxml.jackson.annotation.JsonTypeInfo.As.PROPERTY, false);
            this.writer = writer;
        }
        @Override public com.fasterxml.jackson.databind.jsontype.TypeDeserializer forProperty(
            final com.fasterxml.jackson.databind.BeanProperty property) { throw new AssertionError("type deserializer forProperty"); }
        @Override public com.fasterxml.jackson.databind.jsontype.TypeIdResolver getTypeIdResolver() {
            throw new AssertionError("type resolver lookup");
        }
        @Override public Object deserializeTypedFromAny(final com.fasterxml.jackson.core.JsonParser parser,
            final com.fasterxml.jackson.databind.DeserializationContext context) { throw new AssertionError("type deserializer execution"); }
    }

    private static final class RetainingTypeDeserializer3 extends tools.jackson.databind.jsontype.impl.AsPropertyTypeDeserializer {
        private final Object writer;
        RetainingTypeDeserializer3(final Object writer) {
            super(tools.jackson.databind.json.JsonMapper.builder().build().constructType(TypeWrappedValue.class), null, "@type", false,
                null, com.fasterxml.jackson.annotation.JsonTypeInfo.As.PROPERTY, false);
            this.writer = writer;
        }
        @Override public tools.jackson.databind.jsontype.TypeDeserializer forProperty(
            final tools.jackson.databind.BeanProperty property) { throw new AssertionError("type deserializer forProperty"); }
        @Override public tools.jackson.databind.jsontype.TypeIdResolver getTypeIdResolver() {
            throw new AssertionError("type resolver lookup");
        }
        @Override public Object deserializeTypedFromAny(final tools.jackson.core.JsonParser parser,
            final tools.jackson.databind.DeserializationContext context) { throw new AssertionError("type deserializer execution"); }
    }

    private record RetainedAttribute(Object writer) { }
    private static final AtomicInteger ATTRIBUTE_SERIALIZATIONS = new AtomicInteger();
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = AttributeSerializer2.class)
    @tools.jackson.databind.annotation.JsonSerialize(using = AttributeSerializer3.class)
    public static final class AttributeValue { }
    public static final class AttributeSerializer2 extends com.fasterxml.jackson.databind.JsonSerializer<AttributeValue> {
        @Override public void serialize(final AttributeValue value, final com.fasterxml.jackson.core.JsonGenerator generator,
            final com.fasterxml.jackson.databind.SerializerProvider provider) throws java.io.IOException {
            ATTRIBUTE_SERIALIZATIONS.incrementAndGet();
            try { generator.writeRawValue(json(((RetainedAttribute) provider.getAttribute("retained")).writer(), new PrebuiltComponent())); }
            catch (final Exception failure) { throw new java.io.IOException(failure); }
        }
    }
    public static final class AttributeSerializer3 extends tools.jackson.databind.ValueSerializer<AttributeValue> {
        @Override public void serialize(final AttributeValue value, final tools.jackson.core.JsonGenerator generator,
            final tools.jackson.databind.SerializationContext context) {
            ATTRIBUTE_SERIALIZATIONS.incrementAndGet();
            try { generator.writeRawValue(json(((RetainedAttribute) context.getAttribute("retained")).writer(), new PrebuiltComponent())); }
            catch (final Exception failure) { throw new IllegalStateException(failure); }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"objectIndenter-2", "objectIndenter-3", "arrayIndenter-2", "arrayIndenter-3",
        "typeDeserializer-2", "typeDeserializer-3", "readerGenerator-2", "readerGenerator-3",
        "attributes-2", "attributes-3", "deserializationAttributes-2", "deserializationAttributes-3",
        "perCallAttributes-2", "perCallAttributes-3"})
    void retainedPolicyExtensionsVetoWithoutCallbacks(final String scenario) throws Exception {
        retainedPolicyExtensionProbe(scenario, false);
    }

    @SuppressWarnings("unchecked")
    static void retainedPolicyExtensionProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final Object source = mapper(version);
        final Object writer;
        final Object mapper;
        final var calls = new AtomicInteger();
        if (scenario.startsWith("readerGenerator")) {
            mapper = source;
            final Object reader = mapper.getClass().getMethod("readerFor", Class.class).invoke(mapper, RetainedIdentityValue.class);
            final Object idReader = cacheField(cacheField(reader, "_rootDeserializer"), "_objectIdReader");
            writer = ((RetainingIdGenerator) cacheField(idReader, "generator")).retained;
            RetainingIdGenerator.CALLS.set(0);
        } else {
            writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
            assertNotNull(cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (scenario.contains("Indenter")) {
                final boolean array = scenario.startsWith("array");
                if (version == 2) {
                    final var indenter = new RetainingIndenter2(writer, calls, array);
                    final var printer = new com.fasterxml.jackson.core.util.DefaultPrettyPrinter();
                    mapper = new com.fasterxml.jackson.databind.ObjectMapper().enable(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                        .setDefaultPrettyPrinter(array ? printer.withArrayIndenter(indenter) : printer.withObjectIndenter(indenter));
                } else {
                    final var indenter = new RetainingIndenter3(writer, calls, array);
                    final var printer = new tools.jackson.core.util.DefaultPrettyPrinter();
                    mapper = tools.jackson.databind.json.JsonMapper.builder().enable(tools.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                        .defaultPrettyPrinter(array ? printer.withArrayIndenter(indenter) : printer.withObjectIndenter(indenter)).build();
                }
            } else if (scenario.startsWith("typeDeserializer")) {
                // Register only on the mapper, not as a standalone module bean (which already vetoes).
                if (version == 2) {
                    final var beanSource = new com.fasterxml.jackson.databind.ObjectMapper();
                    final var reader = beanSource.readerFor(TypeWrappedValue.class);
                    final var bean = (com.fasterxml.jackson.databind.JsonDeserializer<?>) cacheField(reader, "_rootDeserializer");
                    final var module = new com.fasterxml.jackson.databind.module.SimpleModule().addDeserializer(TypeWrappedValue.class,
                        (com.fasterxml.jackson.databind.JsonDeserializer<TypeWrappedValue>) (com.fasterxml.jackson.databind.JsonDeserializer<?>)
                            new com.fasterxml.jackson.databind.deser.impl.TypeWrappedDeserializer(new RetainingTypeDeserializer2(writer), bean));
                    mapper = new com.fasterxml.jackson.databind.ObjectMapper().registerModule(module);
                } else {
                    final var beanSource = tools.jackson.databind.json.JsonMapper.builder().build();
                    final var reader = beanSource.readerFor(TypeWrappedValue.class);
                    final var bean = (tools.jackson.databind.ValueDeserializer<?>) cacheField(reader, "_rootDeserializer");
                    final var module = new tools.jackson.databind.module.SimpleModule().addDeserializer(TypeWrappedValue.class,
                        (tools.jackson.databind.ValueDeserializer<TypeWrappedValue>) (tools.jackson.databind.ValueDeserializer<?>)
                            new tools.jackson.databind.deser.impl.TypeWrappedDeserializer(new RetainingTypeDeserializer3(writer), bean));
                    mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(module).build();
                }
            } else {
                mapper = mapper(version);
                final Object attributes;
                if (version == 2) {
                    final var empty = com.fasterxml.jackson.databind.cfg.ContextAttributes.getEmpty();
                    attributes = scenario.startsWith("perCall") ? empty.withPerCallAttribute("retained", new RetainedAttribute(writer))
                        : empty.withSharedAttribute("retained", new RetainedAttribute(writer));
                } else {
                    final var empty = tools.jackson.databind.cfg.ContextAttributes.getEmpty();
                    attributes = scenario.startsWith("perCall") ? empty.withPerCallAttribute("retained", new RetainedAttribute(writer))
                        : empty.withSharedAttribute("retained", new RetainedAttribute(writer));
                }
                setCacheField(cacheField(mapper, scenario.startsWith("deserialization") ? "_deserializationConfig" : "_serializationConfig"),
                    "_attributes", attributes);
            }
        }
        calls.set(0);
        ATTRIBUTE_SERIALIZATIONS.set(0);
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/" + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var method = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded", "()Ljava/lang/String;", null, null);
                    method.visitCode(); method.visitLdcInsn("new"); method.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    method.visitMaxs(1, 1); method.visitEnd(); super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection must not execute indenters");
            assertEquals(0, ATTRIBUTE_SERIALIZATIONS.get(), "inspection must not execute serializers");
            if (scenario.startsWith("readerGenerator")) {
                assertEquals(0, RetainingIdGenerator.CALLS.get(), "inspection must not execute generators");
            }
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()), "retained writer must really be stale");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":\"new\""));
                if (scenario.contains("Indenter")) {
                    final String stale = json(mapper, scenario.startsWith("array") ? new int[] {1} : new TypeWrappedValue());
                    assertTrue(stale.contains("{\"value\":\"old\"}"), stale);
                    assertFalse(stale.contains("added"), stale);
                } else if (scenario.startsWith("attributes") || scenario.startsWith("perCall")) {
                    assertEquals("{\"value\":\"old\"}", json(mapper, new AttributeValue()));
                    assertEquals(1, ATTRIBUTE_SERIALIZATIONS.get());
                }
            }
            assertAll(() -> assertFalse(before, scenario + " retains unchecked writer before mutation"),
                () -> assertFalse(after, scenario + " retains unchecked writer after mutation"));
        }
    }

    private enum RetainedEnum { VALUE }

    @ParameterizedTest @ValueSource(strings = {"generator-2", "generator-3", "node-2", "node-3", "enum-2", "enum-3"})
    void retainedFactoryExtensionsVetoWithoutCallbacks(final String scenario) throws Exception {
        retainedFactoryExtensionProbe(scenario, false);
    }

    static void retainedFactoryExtensionProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object retained = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained, "separate unregistered mapper must prefetch the DTO serializer");
        final var calls = new AtomicInteger();
        final Object mapper;
        if (scenario.startsWith("generator")) {
            if (version == 2) {
                final com.fasterxml.jackson.core.util.JsonGeneratorDecorator decorator = (factory, generator) -> {
                    calls.incrementAndGet();
                    return new com.fasterxml.jackson.core.util.JsonGeneratorDelegate(generator) {
                        @Override public void writeString(final String value) throws java.io.IOException {
                            delegate.writeRawValue(((com.fasterxml.jackson.databind.ObjectWriter) writer)
                                .writeValueAsString(new PrebuiltComponent()));
                        }
                    };
                };
                mapper = new com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
                    .addDecorator(decorator).build());
            } else {
                final tools.jackson.core.util.JsonGeneratorDecorator decorator = (factory, generator) -> {
                    calls.incrementAndGet();
                    return new tools.jackson.core.util.JsonGeneratorDelegate(generator) {
                        @Override public tools.jackson.core.JsonGenerator writeString(final String value) {
                            delegate.writeRawValue(((tools.jackson.databind.ObjectWriter) writer)
                                .writeValueAsString(new PrebuiltComponent()));
                            return this;
                        }
                    };
                };
                mapper = tools.jackson.databind.json.JsonMapper.builder(tools.jackson.core.json.JsonFactory.builder()
                    .addDecorator(decorator).build()).build();
            }
        } else if (scenario.startsWith("node")) {
            if (version == 2) {
                mapper = new com.fasterxml.jackson.databind.ObjectMapper().setNodeFactory(
                    new com.fasterxml.jackson.databind.node.JsonNodeFactory(false) {
                        private static final long serialVersionUID = 1L;
                        @Override public com.fasterxml.jackson.databind.node.ObjectNode objectNode() {
                            calls.incrementAndGet();
                            try { return super.objectNode().put("retained", json(writer, new PrebuiltComponent())); }
                            catch (final Exception failure) { throw new IllegalStateException(failure); }
                        }
                    });
            } else {
                mapper = tools.jackson.databind.json.JsonMapper.builder().nodeFactory(
                    new tools.jackson.databind.node.JsonNodeFactory() {
                        private static final long serialVersionUID = 1L;
                        @Override public tools.jackson.databind.node.ObjectNode objectNode() {
                            calls.incrementAndGet();
                            try { return super.objectNode().put("retained", json(writer, new PrebuiltComponent())); }
                            catch (final Exception failure) { throw new IllegalStateException(failure); }
                        }
                    }).build();
            }
        } else if (version == 2) {
            mapper = new com.fasterxml.jackson.databind.ObjectMapper().setEnumNamingStrategy(name -> {
                calls.incrementAndGet();
                try { return json(writer, new PrebuiltComponent()); }
                catch (final Exception failure) { throw new IllegalStateException(failure); }
            });
        } else {
            mapper = tools.jackson.databind.json.JsonMapper.builder().enumNamingStrategy((config, type, name) -> {
                calls.incrementAndGet();
                try { return json(writer, new PrebuiltComponent()); }
                catch (final Exception failure) { throw new IllegalStateException(failure); }
            }).build();
        }
        assertEquals(0, calls.get(), "fixture must not execute the extension");
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var method = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded",
                        "()Ljava/lang/String;", null, null);
                    method.visitCode(); method.visitLdcInsn("new"); method.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    method.visitMaxs(1, 1); method.visitEnd(); super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection must not execute decorators, node factories or enum naming");
            assertSame(retained, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":\"new\""));
                final String stale = scenario.startsWith("node")
                    ? mapper.getClass().getMethod("createObjectNode").invoke(mapper).toString()
                    : json(mapper, scenario.startsWith("enum") ? RetainedEnum.VALUE : "unrelated root");
                final String encoded = "\"{\\\"value\\\":\\\"old\\\"}\"";
                assertEquals(scenario.startsWith("node") ? "{\"retained\":" + encoded + "}"
                    : scenario.startsWith("enum") ? encoded : "{\"value\":\"old\"}", stale);
                assertTrue(calls.get() > 0, "serving path must actually execute the retaining extension");
            }
            assertAll(() -> assertFalse(before, scenario + " retains unchecked writer before mutation"),
                () -> assertFalse(after, scenario + " retains unchecked writer after mutation"));
        }
    }

    @ParameterizedTest @CsvSource({"2,absent", "3,absent", "2,arrayList", "3,arrayList", "2,listOf", "3,listOf",
        "2,emptyList", "3,emptyList", "2,opaqueList", "3,opaqueList", "2,subclass", "3,subclass",
        "2,escapes", "3,escapes", "2,input", "3,input", "2,output", "3,output"})
    void streamFactoryEmptyAndOpaqueControls(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final Object factory = cacheField(mapper, version == 2 ? "_jsonFactory" : "_streamFactory");
        final Object extension = switch (kind) {
            case "arrayList" -> new java.util.ArrayList<>();
            case "listOf" -> List.of();
            case "emptyList" -> java.util.Collections.emptyList();
            case "opaqueList" -> java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {List.class}, (proxy, method, arguments) -> { throw new AssertionError("list callback"); });
            case "subclass" -> version == 2 ? new com.fasterxml.jackson.core.JsonFactory() {
                private static final long serialVersionUID = 1L;
                @Override public com.fasterxml.jackson.core.io.CharacterEscapes getCharacterEscapes() {
                    throw new AssertionError("factory accessor");
                }
            } : new tools.jackson.core.json.JsonFactory() {
                private static final long serialVersionUID = 1L;
                @Override public tools.jackson.core.io.CharacterEscapes getCharacterEscapes() {
                    throw new AssertionError("factory accessor");
                }
            };
            case "escapes" -> version == 2 ? new com.fasterxml.jackson.core.io.CharacterEscapes() {
                private static final long serialVersionUID = 1L;
                @Override public int[] getEscapeCodesForAscii() { throw new AssertionError("escapes callback"); }
                @Override public com.fasterxml.jackson.core.SerializableString getEscapeSequence(final int ch) {
                    throw new AssertionError("escapes callback");
                }
            } : new tools.jackson.core.io.CharacterEscapes() {
                private static final long serialVersionUID = 1L;
                @Override public int[] getEscapeCodesForAscii() { throw new AssertionError("escapes callback"); }
                @Override public tools.jackson.core.SerializableString getEscapeSequence(final int ch) {
                    throw new AssertionError("escapes callback");
                }
            };
            case "input" -> version == 2 ? new com.fasterxml.jackson.core.io.InputDecorator() {
                private static final long serialVersionUID = 1L;
                @Override public java.io.InputStream decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final java.io.InputStream input) { throw new AssertionError("input callback"); }
                @Override public java.io.InputStream decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final byte[] input, final int offset, final int length) { throw new AssertionError("input callback"); }
                @Override public java.io.Reader decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final java.io.Reader input) { throw new AssertionError("input callback"); }
            } : new tools.jackson.core.io.InputDecorator() {
                private static final long serialVersionUID = 1L;
                @Override public java.io.InputStream decorate(final tools.jackson.core.io.IOContext context,
                    final java.io.InputStream input) { throw new AssertionError("input callback"); }
                @Override public java.io.InputStream decorate(final tools.jackson.core.io.IOContext context,
                    final byte[] input, final int offset, final int length) { throw new AssertionError("input callback"); }
                @Override public java.io.Reader decorate(final tools.jackson.core.io.IOContext context,
                    final java.io.Reader input) { throw new AssertionError("input callback"); }
            };
            case "output" -> version == 2 ? new com.fasterxml.jackson.core.io.OutputDecorator() {
                private static final long serialVersionUID = 1L;
                @Override public java.io.OutputStream decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final java.io.OutputStream output) { throw new AssertionError("output callback"); }
                @Override public java.io.Writer decorate(final com.fasterxml.jackson.core.io.IOContext context,
                    final java.io.Writer output) { throw new AssertionError("output callback"); }
            } : new tools.jackson.core.io.OutputDecorator() {
                private static final long serialVersionUID = 1L;
                @Override public java.io.OutputStream decorate(final tools.jackson.core.io.IOContext context,
                    final java.io.OutputStream output) { throw new AssertionError("output callback"); }
                @Override public java.io.Writer decorate(final tools.jackson.core.io.IOContext context,
                    final java.io.Writer output) { throw new AssertionError("output callback"); }
            };
            default -> null;
        };
        if (kind.equals("subclass")) { setCacheField(mapper, version == 2 ? "_jsonFactory" : "_streamFactory", extension); }
        else {
            setCacheField(factory, switch (kind) {
                case "escapes" -> "_characterEscapes";
                case "input" -> "_inputDecorator";
                case "output" -> "_outputDecorator";
                default -> "_generatorDecorators";
            }, extension);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean eligible = List.of("absent", "arrayList", "listOf", "emptyList").contains(kind);
            assertAll(() -> assertEquals(eligible, guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertEquals(eligible, guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
        }
    }

    @ParameterizedTest @CsvSource({"2,absent", "3,absent", "2,LOWER_CAMEL_CASE", "3,LOWER_CAMEL_CASE",
        "2,UPPER_CAMEL_CASE", "3,UPPER_CAMEL_CASE", "2,SNAKE_CASE", "3,SNAKE_CASE", "2,UPPER_SNAKE_CASE", "3,UPPER_SNAKE_CASE",
        "2,LOWER_CASE", "3,LOWER_CASE", "2,KEBAB_CASE", "3,KEBAB_CASE", "2,LOWER_DOT_CASE", "3,LOWER_DOT_CASE",
        "2,subclass", "3,subclass", "2,nodeDefault", "3,nodeDefault"})
    void standardEnumNamingAndNodeFactoryControls(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final String prefix = version == 2 ? "com.fasterxml.jackson" : "tools.jackson";
        final Object naming = kind.equals("subclass")
            ? version == 2 ? new com.fasterxml.jackson.databind.EnumNamingStrategies.LowerCamelCaseStrategy() {
                @Override public String convertEnumToExternalName(final String name) { throw new AssertionError("naming callback"); }
            } : new tools.jackson.databind.EnumNamingStrategies.LowerCamelCaseStrategy() {
                @Override public String convertEnumToExternalName(final tools.jackson.databind.cfg.MapperConfig<?> config,
                    final tools.jackson.databind.introspect.AnnotatedClass type, final String name) {
                    throw new AssertionError("naming callback");
                }
            } : kind.equals("absent") || kind.equals("nodeDefault") ? null
                : Class.forName(prefix + ".databind.EnumNamingStrategies").getField(kind).get(null);
        for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
            final Object configuration = cacheField(mapper, config);
            final Object base = cacheField(configuration, "_base");
            setCacheField(base, "_enumNamingStrategy", naming);
            if (kind.equals("nodeDefault") && (version == 3 || config.equals("_deserializationConfig"))) {
                final Object factory = version == 2 ? new com.fasterxml.jackson.databind.node.JsonNodeFactory(false)
                    : new tools.jackson.databind.node.JsonNodeFactory();
                setCacheField(version == 2 ? configuration : base, "_nodeFactory", factory);
            }
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertAll(() -> assertEquals(!kind.equals("subclass"), guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertEquals(!kind.equals("subclass"), guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
        }
    }

    private static final class IterableWriter extends com.fasterxml.jackson.databind.ObjectWriter implements Iterable<Object> {
        private static final long serialVersionUID = 1L;
        private final AtomicInteger calls = new AtomicInteger();
        IterableWriter(final com.fasterxml.jackson.databind.ObjectWriter source) { super(source, source.getConfig()); }
        @Override public java.util.Iterator<Object> iterator() { calls.incrementAndGet(); return java.util.Collections.emptyIterator(); }
    }

    private static final class MapWriter extends com.fasterxml.jackson.databind.ObjectWriter implements java.util.Map<String, Object> {
        private static final long serialVersionUID = 1L;
        private final AtomicInteger calls = new AtomicInteger();
        MapWriter(final com.fasterxml.jackson.databind.ObjectWriter source) { super(source, source.getConfig()); }
        @Override public int size() { throw new AssertionError("map size"); }
        @Override public boolean isEmpty() { throw new AssertionError("map isEmpty"); }
        @Override public boolean containsKey(final Object key) { throw new AssertionError("map containsKey"); }
        @Override public boolean containsValue(final Object value) { throw new AssertionError("map containsValue"); }
        @Override public Object get(final Object key) { throw new AssertionError("map get"); }
        @Override public Object put(final String key, final Object value) { throw new AssertionError("map put"); }
        @Override public Object remove(final Object key) { throw new AssertionError("map remove"); }
        @Override public void putAll(final java.util.Map<? extends String, ?> entries) { throw new AssertionError("map putAll"); }
        @Override public void clear() { throw new AssertionError("map clear"); }
        @Override public java.util.Set<String> keySet() { throw new AssertionError("map keySet"); }
        @Override public java.util.Collection<Object> values() { calls.incrementAndGet(); return List.of(); }
        @Override public java.util.Set<java.util.Map.Entry<String, Object>> entrySet() { throw new AssertionError("map entrySet"); }
    }

    private static final class IterableReader extends com.fasterxml.jackson.databind.ObjectReader implements Iterable<Object> {
        private static final long serialVersionUID = 1L;
        private final AtomicInteger calls = new AtomicInteger();
        IterableReader(final com.fasterxml.jackson.databind.ObjectReader source) { super(source, source.getConfig()); }
        @Override public java.util.Iterator<Object> iterator() { calls.incrementAndGet(); return java.util.Collections.emptyIterator(); }
    }

    @ParameterizedTest @ValueSource(strings = {"pretty", "iterableWriter", "mapWriter", "iterableReader", "inclusion-2", "inclusion-3", "typeWrapped"})
    void opaqueRetainedSerializationStateVetoes(final String scenario) throws Exception {
        opaqueRetainedSerializationProbe(scenario, false);
    }

    static void opaqueRetainedSerializationProbe(final String scenario, final boolean mutate) throws Exception {
        final Object mapper;
        final Object holder;
        final AtomicInteger calls;
        final Object retainedWriter;
        if (scenario.equals("pretty")) {
            final var printer = new RetainingPrettyPrinter();
            mapper = new com.fasterxml.jackson.databind.ObjectMapper().enable(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                .setDefaultPrettyPrinter(printer);
            holder = mapper;
            calls = printer.calls;
            retainedWriter = printer.retained;
        } else if (scenario.endsWith("Writer") || scenario.endsWith("Reader")) {
            final var source = new com.fasterxml.jackson.databind.ObjectMapper();
            if (scenario.equals("iterableReader")) {
                final var reader = new IterableReader(source.readerFor(PrebuiltComponent.class));
                holder = reader;
                calls = reader.calls;
                retainedWriter = null;
            } else {
                final var writer = source.writerFor(PrebuiltComponent.class);
                retainedWriter = writer;
                if (scenario.equals("mapWriter")) {
                    final var map = new MapWriter(writer);
                    holder = map;
                    calls = map.calls;
                } else {
                    final var iterable = new IterableWriter(writer);
                    holder = iterable;
                    calls = iterable.calls;
                }
            }
            source.clearCaches();
            mapper = source;
        } else if (scenario.startsWith("inclusion")) {
            mapper = mapper(scenario.endsWith("2") ? 2 : 3);
            final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, InclusionValue.class);
            final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
            final Object property = ((Object[]) cacheField(serializer, "_props"))[0];
            final var filter = (RetainingInclusionFilter) cacheField(property, "_suppressableValue");
            calls = filter.calls;
            calls.set(0);
            retainedWriter = filter.retained;
            holder = mapper;
        } else {
            final var source = new com.fasterxml.jackson.databind.ObjectMapper();
            final var writer = source.writerFor(TypeWrappedValue.class);
            final var bean = (com.fasterxml.jackson.databind.JsonSerializer<?>) cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
            final var resolver = new RetainingTypeIdResolver();
            final var wrapped = new com.fasterxml.jackson.databind.ser.impl.TypeWrappedSerializer(
                new com.fasterxml.jackson.databind.jsontype.impl.AsPropertyTypeSerializer(resolver, null, "@type"), bean);
            final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
            module.addSerializer(TypeWrappedValue.class, wrapped);
            mapper = new com.fasterxml.jackson.databind.ObjectMapper().registerModule(module);
            holder = mapper;
            calls = resolver.calls;
            retainedWriter = resolver.retained;
        }
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/" + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var method = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded", "()Ljava/lang/String;", null, null);
                    method.visitCode();
                    method.visitLdcInsn("new");
                    method.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    method.visitMaxs(1, 1);
                    method.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("holder", holder);
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            final int inspectionCalls = calls.get();
            if (mutate) {
                assertTrue(json(new com.fasterxml.jackson.databind.ObjectMapper(), new PrebuiltComponent()).contains("\"added\":\"new\""));
                if (retainedWriter != null) { assertEquals("{\"value\":\"old\"}", json(retainedWriter, new PrebuiltComponent())); }
                if (scenario.endsWith("Writer")) { assertEquals("{\"value\":\"old\"}", json(holder, new PrebuiltComponent())); }
                if (scenario.equals("pretty")) {
                    assertTrue(json(mapper, new TypeWrappedValue()).contains("\"retained\":{\"value\":\"old\"}"));
                } else if (scenario.startsWith("inclusion")) {
                    assertEquals("{\"value\":\"visible\"}", json(mapper, new InclusionValue()), "old writer fails to suppress property");
                    assertEquals("{}", json(mapper(scenario.endsWith("2") ? 2 : 3), new InclusionValue()));
                } else if (scenario.equals("typeWrapped")) {
                    final var tree = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json(mapper, new TypeWrappedValue()));
                    assertEquals("{\"value\":\"old\"}", tree.get("@type").asText());
                }
            }
            assertAll(() -> assertFalse(before, scenario + " must veto before mutation"),
                () -> assertFalse(after, scenario + " must veto after mutation"),
                () -> assertEquals(0, inspectionCalls, "inspection must not invoke callbacks or container methods"));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void defaultOrNullPrettyPrintersStayEligible(final int version, final boolean absent) throws Exception {
        final Object mapper = mapper(version);
        final Object config = cacheField(mapper, "_serializationConfig");
        assertEquals((version == 2 ? "com.fasterxml.jackson" : "tools.jackson") + ".core.util.DefaultPrettyPrinter",
            cacheField(config, "_defaultPrettyPrinter").getClass().getName());
        if (absent) { setCacheField(config, "_defaultPrettyPrinter", null); }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,root", "3,root", "2,separators", "3,separators", "2,indenterSubclass", "3,indenterSubclass"})
    void opaqueDefaultPrinterMembersVetoWithoutCallbacks(final int version, final String member) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper(version), PrebuiltComponent.class);
        final Object printer = version == 2 ? new com.fasterxml.jackson.core.util.DefaultPrettyPrinter()
            : new tools.jackson.core.util.DefaultPrettyPrinter();
        setCacheField(cacheField(mapper, "_serializationConfig"), "_defaultPrettyPrinter", printer);
        final Object extension;
        if (member.equals("root")) {
            extension = version == 2 ? new com.fasterxml.jackson.core.io.SerializedString(" ") {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public int appendUnquoted(final char[] buffer, final int offset) { throw new AssertionError("separator callback"); }
            } : new tools.jackson.core.io.SerializedString(" ") {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public int appendUnquoted(final char[] buffer, final int offset) { throw new AssertionError("separator callback"); }
            };
        } else if (member.equals("separators")) {
            extension = version == 2 ? new com.fasterxml.jackson.core.util.Separators() {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public String getRootSeparator() { throw new AssertionError("separators callback"); }
            } : new tools.jackson.core.util.Separators() {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public String getRootSeparator() { throw new AssertionError("separators callback"); }
            };
        } else {
            extension = version == 2 ? new com.fasterxml.jackson.core.util.DefaultIndenter() {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public boolean isInline() { throw new AssertionError("indenter callback"); }
            } : new tools.jackson.core.util.DefaultIndenter() {
                private static final long serialVersionUID = 1L;
                private final transient Object retained = writer;
                @Override public boolean isInline() { throw new AssertionError("indenter callback"); }
            };
        }
        setCacheField(printer, member.equals("root") ? version == 2 ? "_rootSeparator" : "_rootValueSeparator"
            : member.equals("separators") ? "_separators" : "_objectIndenter", extension);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
        }
    }

    @ParameterizedTest @CsvSource({"2,default", "3,default", "2,nop", "3,nop", "2,fixed", "3,fixed"})
    void exactIntrinsicIndentersStayEligible(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final Object printer = version == 2 ? new com.fasterxml.jackson.core.util.DefaultPrettyPrinter()
            : new tools.jackson.core.util.DefaultPrettyPrinter();
        setCacheField(cacheField(mapper, "_serializationConfig"), "_defaultPrettyPrinter", printer);
        final Object indenter = version == 2 ? switch (kind) {
            case "nop" -> new com.fasterxml.jackson.core.util.DefaultPrettyPrinter.NopIndenter();
            case "fixed" -> new com.fasterxml.jackson.core.util.DefaultPrettyPrinter.FixedSpaceIndenter();
            default -> new com.fasterxml.jackson.core.util.DefaultIndenter("  ", "\n");
        } : switch (kind) {
            case "nop" -> new tools.jackson.core.util.DefaultPrettyPrinter.NopIndenter();
            case "fixed" -> new tools.jackson.core.util.DefaultPrettyPrinter.FixedSpaceIndenter();
            default -> new tools.jackson.core.util.DefaultIndenter("  ", "\n");
        };
        setCacheField(printer, "_objectIndenter", indenter);
        setCacheField(printer, "_arrayIndenter", indenter);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,absent", "3,absent", "2,hashMap", "3,hashMap", "2,emptyMap", "3,emptyMap",
        "2,mapOf", "3,mapOf", "2,opaqueMap", "3,opaqueMap", "2,subclass", "3,subclass"})
    void contextAttributeEmptyAndOpaqueControls(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final java.util.Map<?, ?> values = switch (kind) {
            case "hashMap" -> new java.util.HashMap<>();
            case "emptyMap" -> java.util.Collections.emptyMap();
            case "opaqueMap" -> (java.util.Map<?, ?>) java.lang.reflect.Proxy.newProxyInstance(
                JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader(), new Class<?>[] {java.util.Map.class},
                (proxy, method, arguments) -> { throw new AssertionError("attribute map callback: " + method); });
            default -> java.util.Map.of();
        };
        final Object attributes;
        if (kind.equals("absent")) { attributes = null; }
        else if (version == 2) {
            attributes = kind.equals("subclass") ? new com.fasterxml.jackson.databind.cfg.ContextAttributes.Impl(values) {
                private static final long serialVersionUID = 1L;
                @Override public Object getAttribute(final Object key) { throw new AssertionError("attribute callback"); }
            } : com.fasterxml.jackson.databind.cfg.ContextAttributes.getEmpty().withSharedAttributes(values);
        } else {
            attributes = kind.equals("subclass") ? new tools.jackson.databind.cfg.ContextAttributes.Impl(values) {
                private static final long serialVersionUID = 1L;
                @Override public Object getAttribute(final Object key) { throw new AssertionError("attribute callback"); }
            } : tools.jackson.databind.cfg.ContextAttributes.getEmpty().withSharedAttributes(values);
        }
        for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
            setCacheField(cacheField(mapper, config), "_attributes", attributes);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean eligible = !kind.equals("opaqueMap") && !kind.equals("subclass");
            assertAll(() -> assertEquals(eligible, guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertEquals(eligible, guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void intrinsicScalarSuppressionDefaultsAndEmptyMarkerStayEligible(final int version) throws Exception {
        final Object mapper = mapper(version);
        assertEquals("{}", json(mapper, new ScalarInclusionDefaults()));
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, ScalarInclusionDefaults.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        final Object[] properties = (Object[]) cacheField(serializer, "_props");
        assertEquals(10, properties.length);
        for (final Object property : properties) { assertNotNull(cacheField(property, "_suppressableValue")); }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"filter-2", "writer-2", "writer-3"})
    void roundTwentyOneRetainedSerializationStateVetoes(final String scenario) throws Exception {
        roundTwentyOneProbe(scenario, false);
    }

    static void roundTwentyOneProbe(final String scenario, final boolean mutate) throws Exception {
        final boolean jackson2 = scenario.endsWith("2");
        final Object mapper = mapper(jackson2 ? 2 : 3);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "writer must retain a prefetched serializer");
        final var calls = new AtomicInteger();
        if (scenario.startsWith("filter")) {
            final var filter = new com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter() {
                private final Object retainedSerializer = serializer;
                @Override public void serializeAsField(final Object bean, final com.fasterxml.jackson.core.JsonGenerator generator,
                    final com.fasterxml.jackson.databind.SerializerProvider provider,
                    final com.fasterxml.jackson.databind.ser.PropertyWriter property) {
                    calls.incrementAndGet();
                    throw new AssertionError("filter must not execute: " + retainedSerializer);
                }
            };
            ((com.fasterxml.jackson.databind.ObjectMapper) mapper).setFilterProvider(
                new com.fasterxml.jackson.databind.ser.impl.SimpleFilterProvider().addFilter("retained", filter));
        }
        if (jackson2) { ((com.fasterxml.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        else { ((tools.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        final Object contexts = cacheField(mapper, jackson2 ? "_serializerProvider" : "_serializationContexts");
        final Object cache = cacheField(cacheField(contexts, jackson2 ? "_serializerCache" : "_cache"), "_sharedMap");
        final var entries = new AtomicInteger();
        cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
            (java.util.function.BiConsumer<Object, Object>) (key, value) -> entries.incrementAndGet());
        assertEquals(0, entries.get(), "mapper serializer cache must be empty");
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var method = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded",
                        "()Ljava/lang/String;", null, null);
                    method.visitCode();
                    method.visitLdcInsn("new");
                    method.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    method.visitMaxs(1, 1);
                    method.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            if (scenario.startsWith("writer")) { context.getBeanFactory().registerSingleton("writer", writer); }
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            if (mutate) {
                // Serialize directly through the retained writer, never through its owning filter.
                assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()));
                final String fresh = json(mapper(jackson2 ? 2 : 3), new PrebuiltComponent());
                assertTrue(fresh.contains("\"added\":\"new\""), fresh);
            }
            assertEquals(0, calls.get(), "inspection and stale-state proof must not execute filters");
            assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            assertAll(() -> assertFalse(before, scenario + " retains serializer outside mapper caches"),
                () -> assertFalse(after, scenario + " post-check must veto retained serializer"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundTwentyOneEmptyConfiguredFilterProviderFailsClosed(final int version) throws Exception {
        final Object mapper = mapper(version);
        final Object filters = version == 2 ? new com.fasterxml.jackson.databind.ser.impl.SimpleFilterProvider()
            : new tools.jackson.databind.ser.std.SimpleFilterProvider();
        setCacheField(cacheField(mapper, "_serializationConfig"), "_filterProvider", filters);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)));
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"mapper-2", "generator-2", "generator-3", "resolver-2", "resolver-3",
        "dateFormat-2", "dateFormat-3"})
    void retainedMapperOrIdentityGeneratorWriterVetoes(final String scenario) throws Exception {
        retainedMapperOrIdentityGeneratorProbe(scenario, false);
    }

    static void retainedMapperOrIdentityGeneratorProbe(final String scenario, final boolean mutate) throws Exception {
        final boolean subclass = scenario.startsWith("mapper");
        final boolean resolving = scenario.startsWith("resolver");
        final int version = scenario.endsWith("2") ? 2 : 3;
        final var dateFormat = scenario.startsWith("dateFormat") ? new RetainingDateFormat() : null;
        final Object mapper = subclass ? new RetainingMapper2() : dateFormat == null ? mapper(version)
            : version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper().setDateFormat(dateFormat)
                : tools.jackson.databind.json.JsonMapper.builder().defaultDateFormat(dateFormat).build();
        final Object writer;
        final RetainingIdGenerator generator;
        final RetainingIdResolver resolver;
        if (subclass) {
            generator = null;
            resolver = null;
            writer = ((RetainingMapper2) mapper).retained;
            ((RetainingMapper2) mapper).clearCaches();
            assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
            assertNull(((AtomicReference<?>) cacheField(serializerCache(mapper), "_readOnlyMap")).get());
        } else if (resolving) {
            generator = null;
            final Object reader = mapper.getClass().getMethod("readerFor", Class.class)
                .invoke(mapper, RetainedResolvedIdentityValue.class);
            final Object rootDeserializer = cacheField(reader, "_rootDeserializer");
            resolver = (RetainingIdResolver) cacheField(cacheField(rootDeserializer, "_objectIdReader"), "resolver");
            writer = resolver.retained;
            assertFalse(((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).isEmpty());
            assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        } else if (dateFormat != null) {
            generator = null;
            resolver = null;
            writer = dateFormat.retained;
            dateFormat.calls.set(0);
            assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        } else {
            resolver = null;
            final Object rootWriter = mapper.getClass().getMethod("writerFor", Class.class)
                .invoke(mapper, RetainedIdentityValue.class);
            final Object rootSerializer = cacheField(cacheField(rootWriter, "_prefetch"), "valueSerializer");
            generator = (RetainingIdGenerator) cacheField(cacheField(rootSerializer, "_objectIdWriter"), "generator");
            writer = generator.retained;
            retainRootSerializers(mapper, version, RetainedIdentityValue.class);
            RetainingIdGenerator.CALLS.set(0);
        }
        final Object retained = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained, "fixture must retain the component serializer outside mapper caches");
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var method = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded",
                        "()Ljava/lang/String;", null, null);
                    method.visitCode();
                    method.visitLdcInsn("new");
                    method.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    method.visitMaxs(1, 1);
                    method.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertSame(retained, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
            if (subclass) {
                assertEquals(0, ((RetainingMapper2) mapper).calls.get(), "inspection must not execute mapper overrides");
            } else if (generator != null) {
                assertSame(writer, generator.retained);
                assertEquals(0, RetainingIdGenerator.CALLS.get(), "inspection must not invoke any generator method");
            } else if (resolver != null) {
                assertSame(writer, resolver.retained);
            } else {
                assertEquals(0, dateFormat.calls.get(), "inspection must not execute date formats, including clone");
            }
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(subclass ? mapper : writer, new PrebuiltComponent()));
                if (dateFormat != null) {
                    assertEquals("\"{\\\"value\\\":\\\"old\\\"}\"", json(mapper, new java.util.Date(0)));
                    assertTrue(dateFormat.calls.get() > 0, "date serialization must use the retaining date format");
                }
                final String fresh = json(mapper(version), new PrebuiltComponent());
                assertTrue(fresh.contains("\"added\":\"new\""), fresh);
            }
            assertAll(() -> assertFalse(before, scenario + " retains an unchecked writer"),
                () -> assertFalse(after, scenario + " post-check must veto retained writer"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"visibility-2", "visibility-3", "timeZone-2", "timeZone-3",
        "formatterZone-2", "formatterZone-3"})
    void retainedVisibilityOrTimeZoneWriterVetoesWithoutCallbacks(final String scenario) throws Exception {
        retainedVisibilityOrTimeZoneProbe(scenario, false);
    }

    @com.fasterxml.jackson.annotation.JsonTypeInfo(use = com.fasterxml.jackson.annotation.JsonTypeInfo.Id.CLASS)
    public static final class ValidatorDecision { public int value = 1; }
    public static final class InclusionDecision { public String selected; }

    public static final class RetainingValidator2 extends com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator.Base {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingValidator2(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public Validity validateBaseType(final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config,
            final com.fasterxml.jackson.databind.JavaType type) {
            return state.includesAdded() ? Validity.ALLOWED : Validity.DENIED;
        }
    }
    public static final class RetainingValidator3 extends tools.jackson.databind.jsontype.PolymorphicTypeValidator.Base {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingValidator3(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public Validity validateBaseType(final tools.jackson.databind.DatabindContext context,
            final tools.jackson.databind.JavaType type) {
            return state.includesAdded() ? Validity.ALLOWED : Validity.DENIED;
        }
    }
    public static final class RetainingWriteConstraints2 extends com.fasterxml.jackson.core.StreamWriteConstraints {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingWriteConstraints2(final RetainedConfigurationWriter state) { super(1000); this.state = state; }
        @Override public void validateNestingDepth(final int depth) {
            if (!state.includesAdded()) { throw new IllegalStateException("retained old shape"); }
        }
    }
    public static final class RetainingWriteConstraints3 extends tools.jackson.core.StreamWriteConstraints {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingWriteConstraints3(final RetainedConfigurationWriter state) { super(1000); this.state = state; }
        @Override public void validateNestingDepth(final int depth) {
            if (!state.includesAdded()) { throw new IllegalStateException("retained old shape"); }
        }
    }
    public static final class RetainingReadConstraints2 extends com.fasterxml.jackson.core.StreamReadConstraints {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingReadConstraints2(final RetainedConfigurationWriter state) { super(1000, -1L, 1000, 1000, 1000, -1L); this.state = state; }
        @Override public void validateNestingDepth(final int depth) {
            if (!state.includesAdded()) { throw new IllegalStateException("retained old shape"); }
        }
    }
    public static final class RetainingReadConstraints3 extends tools.jackson.core.StreamReadConstraints {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingReadConstraints3(final RetainedConfigurationWriter state) { super(1000, -1L, -1L, 1000, 1000, 1000); this.state = state; }
        @Override public void validateNestingDepth(final int depth) {
            if (!state.includesAdded()) { throw new IllegalStateException("retained old shape"); }
        }
    }
    public static final class RetainingInclusion extends com.fasterxml.jackson.annotation.JsonInclude.Value {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingInclusion(final RetainedConfigurationWriter state) { super(null, null, null, null); this.state = state; }
        @Override public com.fasterxml.jackson.annotation.JsonInclude.Include getValueInclusion() {
            return state.includesAdded() ? com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS
                : com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
        }
        @Override public com.fasterxml.jackson.annotation.JsonInclude.Value withOverrides(
            final com.fasterxml.jackson.annotation.JsonInclude.Value overrides) { state.calls.incrementAndGet(); return this; }
        @Override public boolean equals(final Object other) { throw new AssertionError("inclusion equals must not execute"); }
        @Override public int hashCode() { throw new AssertionError("inclusion hashCode must not execute"); }
    }
    public static final class RetainingTypeResolverProvider extends tools.jackson.databind.jsontype.TypeResolverProvider {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingTypeResolverProvider(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public tools.jackson.databind.jsontype.TypeSerializer findTypeSerializer(
            final tools.jackson.databind.SerializationContext context, final tools.jackson.databind.JavaType type,
            final tools.jackson.databind.introspect.AnnotatedClass annotated) {
            final boolean added = state.includesAdded();
            if (!type.hasRawClass(VisibilityDecision.class)) { return null; }
            return new tools.jackson.databind.jsontype.impl.StdTypeResolverBuilder(
                com.fasterxml.jackson.annotation.JsonTypeInfo.Id.NAME, com.fasterxml.jackson.annotation.JsonTypeInfo.As.PROPERTY,
                "@type").buildTypeSerializer(context, type, List.of(
                    new tools.jackson.databind.jsontype.NamedType(VisibilityDecision.class, added ? "new" : "old")));
        }
    }
    public static final class ProviderBuilder extends tools.jackson.databind.json.JsonMapper.Builder {
        ProviderBuilder(final tools.jackson.databind.jsontype.TypeResolverProvider provider) {
            super(new tools.jackson.core.json.JsonFactory());
            typeResolverProvider(provider);
        }
    }

    private static Object uncheckedCollaboratorMapper(final int version, final String kind,
        final RetainedConfigurationWriter state) throws Exception {
        if (kind.equals("validator")) {
            return version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper().setPolymorphicTypeValidator(new RetainingValidator2(state))
                : tools.jackson.databind.json.JsonMapper.builder().polymorphicTypeValidator(new RetainingValidator3(state)).build();
        }
        if (kind.equals("write") || kind.equals("read")) {
            if (version == 2) {
                final var factory = new com.fasterxml.jackson.core.JsonFactory();
                if (kind.equals("write")) { factory.setStreamWriteConstraints(new RetainingWriteConstraints2(state)); }
                else { factory.setStreamReadConstraints(new RetainingReadConstraints2(state)); }
                return new com.fasterxml.jackson.databind.ObjectMapper(factory);
            }
            final var factory = tools.jackson.core.json.JsonFactory.builder();
            if (kind.equals("write")) { factory.streamWriteConstraints(new RetainingWriteConstraints3(state)); }
            else { factory.streamReadConstraints(new RetainingReadConstraints3(state)); }
            return tools.jackson.databind.json.JsonMapper.builder(factory.build()).build();
        }
        if (kind.equals("provider")) { return new ProviderBuilder(new RetainingTypeResolverProvider(state)).build(); }
        final var inclusion = new RetainingInclusion(state);
        if (version == 2) {
            final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            if (kind.equals("defaultInclude")) { mapper.setDefaultPropertyInclusion(inclusion); }
            if (kind.equals("include")) { mapper.configOverride(InclusionDecision.class).setInclude(inclusion); }
            if (kind.equals("includeAsProperty")) { mapper.configOverride(String.class).setIncludeAsProperty(inclusion); }
            return mapper;
        }
        final var builder = tools.jackson.databind.json.JsonMapper.builder();
        if (kind.equals("defaultInclude")) { builder.changeDefaultPropertyInclusion(ignored -> inclusion); }
        if (kind.equals("include")) { builder.withConfigOverride(InclusionDecision.class, override -> override.setInclude(inclusion)); }
        if (kind.equals("includeAsProperty")) { builder.withConfigOverride(String.class, override -> override.setIncludeAsProperty(inclusion)); }
        return builder.build();
    }

    @ParameterizedTest @ValueSource(strings = {"validator-2", "validator-3", "write-2", "write-3", "read-2", "read-3",
        "defaultInclude-2", "defaultInclude-3", "include-2", "include-3", "includeAsProperty-2", "includeAsProperty-3", "provider-3"})
    void uncheckedCollaboratorsRetainingWriterVetoWithoutCallbacks(final String scenario) throws Exception {
        uncheckedCollaboratorProbe(scenario, false);
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void uncheckedCollaboratorsVetoIndependentlyInEitherConfig(final int version) throws Exception {
        final var state = new RetainedConfigurationWriter(version);
        for (final String kind : version == 2 ? List.of("validator", "defaultInclude", "include", "includeAsProperty")
            : List.of("validator", "defaultInclude", "include", "includeAsProperty", "provider")) {
            final Object configured = uncheckedCollaboratorMapper(version, kind, state);
            for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
                final Object mapper = mapper(version);
                final String member = kind.equals("validator") ? "_base"
                    : kind.equals("provider") ? "_typeResolverProvider" : "_configOverrides";
                setCacheField(cacheField(mapper, config), member, cacheField(cacheField(configured,
                    kind.equals("validator") ? "_deserializationConfig" : config), member));
                try (var context = new GenericApplicationContext()) {
                    context.getBeanFactory().registerSingleton("mapper", mapper);
                    context.refresh();
                    state.calls.set(0);
                    assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class)), kind + config),
                        () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)), kind + config));
                    assertEquals(0, state.calls.get());
                }
            }
        }
    }

    public static final class ColdInclusionFilter {
        private static final AtomicInteger CALLS = new AtomicInteger();
        private static Object retained;
        public ColdInclusionFilter() { CALLS.incrementAndGet(); }
        @Override public boolean equals(final Object value) {
            CALLS.incrementAndGet();
            throw new AssertionError("filter must not execute: " + retained.getClass());
        }
        @Override public int hashCode() { throw new AssertionError("filter hashCode must not execute"); }
    }

    @ParameterizedTest @CsvSource({
        "2,value,default,serialization", "2,content,default,serialization",
        "2,value,include,serialization", "2,content,include,serialization",
        "2,value,property,serialization", "2,content,property,serialization",
        "3,value,default,serialization", "3,content,default,serialization",
        "3,value,include,serialization", "3,content,include,serialization",
        "3,value,property,serialization", "3,content,property,serialization",
        "2,value,default,deserialization", "2,content,default,deserialization",
        "2,value,include,deserialization", "2,content,include,deserialization",
        "2,value,property,deserialization", "2,content,property,deserialization",
        "3,value,default,deserialization", "3,content,default,deserialization",
        "3,value,include,deserialization", "3,content,include,deserialization",
        "3,value,property,deserialization", "3,content,property,deserialization"})
    void standardInclusionWithCustomFilterVetoesWithColdCaches(final int version, final String filter,
        final String location, final String config) throws Exception {
        final Object mapper = mapper(version);
        final Object retainedMapper = mapper(version);
        final Object writer = retainedMapper.getClass().getMethod("writerFor", Class.class)
            .invoke(retainedMapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        ColdInclusionFilter.retained = writer;
        ColdInclusionFilter.CALLS.set(0);
        final var inclusion = filter.equals("value")
            ? com.fasterxml.jackson.annotation.JsonInclude.Value.empty().withValueFilter(ColdInclusionFilter.class)
            : com.fasterxml.jackson.annotation.JsonInclude.Value.empty().withContentFilter(ColdInclusionFilter.class);
        assertEquals(com.fasterxml.jackson.annotation.JsonInclude.Value.class, inclusion.getClass());
        final Object overrides = cacheField(cacheField(mapper, "_" + config + "Config"), "_configOverrides");
        if (location.equals("default")) { setCacheField(overrides, "_defaultInclusion", inclusion); }
        else {
            final Object override = version == 2 ? new com.fasterxml.jackson.databind.cfg.MutableConfigOverride()
                : new tools.jackson.databind.cfg.MutableConfigOverride();
            setCacheField(override, location.equals("include") ? "_include" : "_includeAsProperty", inclusion);
            final var values = new java.util.HashMap<Class<?>, Object>();
            values.put(InclusionDecision.class, override);
            setCacheField(overrides, "_overrides", values);
        }
        assertEmptyMapperCaches(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("mapper", mapper);
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEmptyMapperCaches(mapper, version);
            assertAll(() -> assertFalse(before, "standard inclusion retains custom filter pre-check"),
                () -> assertFalse(after, "standard inclusion retains custom filter post-check"),
                () -> assertEquals(0, ColdInclusionFilter.CALLS.get(), "filter must not be constructed or executed"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
        } finally {
            ColdInclusionFilter.retained = null;
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void standardInclusionAndConstraintsStayEligible(final int version) throws Exception {
        final Object mapper = mapper(version);
        final var include = com.fasterxml.jackson.annotation.JsonInclude.Value.construct(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL, com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS);
        for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
            final Object overrides = cacheField(cacheField(mapper, config), "_configOverrides");
            setCacheField(overrides, "_defaultInclusion", include);
            final Object override = version == 2 ? new com.fasterxml.jackson.databind.cfg.MutableConfigOverride()
                : new tools.jackson.databind.cfg.MutableConfigOverride();
            setCacheField(override, "_include", include);
            setCacheField(override, "_includeAsProperty", include);
            final var values = new java.util.HashMap<Class<?>, Object>();
            values.put(InclusionDecision.class, override);
            setCacheField(overrides, "_overrides", values);
        }
        final Object factory = cacheField(mapper, version == 2 ? "_jsonFactory" : "_streamFactory");
        setCacheField(factory, "_streamReadConstraints", version == 2
            ? com.fasterxml.jackson.core.StreamReadConstraints.builder().maxNestingDepth(25).build()
            : tools.jackson.core.StreamReadConstraints.builder().maxNestingDepth(25).build());
        setCacheField(factory, "_streamWriteConstraints", version == 2
            ? com.fasterxml.jackson.core.StreamWriteConstraints.builder().maxNestingDepth(25).build()
            : tools.jackson.core.StreamWriteConstraints.builder().maxNestingDepth(25).build());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
            for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
                final Object overrides = cacheField(cacheField(mapper, config), "_configOverrides");
                setCacheField(overrides, "_defaultInclusion", null);
                final Object override = ((java.util.Map<?, ?>) cacheField(overrides, "_overrides")).get(InclusionDecision.class);
                setCacheField(override, "_include", null);
                setCacheField(override, "_includeAsProperty", null);
            }
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"_serializationConfig", "_deserializationConfig"})
    void nullTypeResolverProviderVetoes(final String config) throws Exception {
        final Object mapper = mapper(3);
        setCacheField(cacheField(mapper, config), "_typeResolverProvider", null);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
        }
    }

    static void uncheckedCollaboratorProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final String kind = scenario.substring(0, scenario.indexOf('-'));
        final var state = new RetainedConfigurationWriter(version);
        final Object mapper = uncheckedCollaboratorMapper(version, kind, state);
        assertEquals(version == 2 ? com.fasterxml.jackson.databind.ObjectMapper.class
            : tools.jackson.databind.json.JsonMapper.class, mapper.getClass());
        final Object retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained);
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var getter = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded", "()Ljava/lang/String;", null, null);
                    getter.visitCode();
                    getter.visitInsn(org.objectweb.asm.Opcodes.ACONST_NULL);
                    getter.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    getter.visitMaxs(1, 1);
                    getter.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            state.calls.set(0);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, state.calls.get(), "inspection must not execute collaborators");
            assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertFalse(json(state.writer, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
                final Object fresh = uncheckedCollaboratorMapper(version, kind, new RetainedConfigurationWriter(version));
                if (kind.equals("validator")) {
                    final String input = "{\"@class\":\"" + ValidatorDecision.class.getName() + "\",\"value\":1}";
                    assertThrows(java.lang.reflect.InvocationTargetException.class, () -> mapper.getClass()
                        .getMethod("readValue", String.class, Class.class).invoke(mapper, input, ValidatorDecision.class));
                    assertNotNull(fresh.getClass().getMethod("readValue", String.class, Class.class)
                        .invoke(fresh, input, ValidatorDecision.class));
                } else if (kind.equals("read")) {
                    assertThrows(java.lang.reflect.InvocationTargetException.class, () -> mapper.getClass()
                        .getMethod("readValue", String.class, Class.class).invoke(mapper, "{\"value\":1}", VisibilityDecision.class));
                    assertNotNull(fresh.getClass().getMethod("readValue", String.class, Class.class)
                        .invoke(fresh, "{\"value\":1}", VisibilityDecision.class));
                } else if (kind.equals("write")) {
                    assertThrows(java.lang.reflect.InvocationTargetException.class, () -> json(mapper, new VisibilityDecision()));
                    assertTrue(json(fresh, new VisibilityDecision()).contains("\"value\":1"));
                } else {
                    final Object decision = kind.equals("provider") ? new VisibilityDecision() : new InclusionDecision();
                    final String stale = json(mapper, decision);
                    final String rebuilt = json(fresh, decision);
                    assertNotEquals(rebuilt, stale, scenario + " must change serving behavior");
                    assertTrue(rebuilt.contains(kind.equals("provider") ? "\"@type\":\"new\"" : "\"selected\":null"), rebuilt);
                    assertFalse(stale.contains(kind.equals("provider") ? "\"@type\":\"new\"" : "\"selected\""), stale);
                }
                assertTrue(state.calls.get() > 0);
            }
            assertAll(() -> assertFalse(before, scenario + " retains an unchecked writer"),
                () -> assertFalse(after, scenario + " post-check must veto retained writer"));
        }
    }

    public static final class NullHandlingDecision {
        public String selected = "initialized";
        public String[] contents = {"initialized"};
    }

    private static final class RetainingSetter extends com.fasterxml.jackson.annotation.JsonSetter.Value {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingSetter(final RetainedConfigurationWriter state) {
            super(com.fasterxml.jackson.annotation.Nulls.DEFAULT, com.fasterxml.jackson.annotation.Nulls.DEFAULT);
            this.state = state;
        }
        @Override public com.fasterxml.jackson.annotation.Nulls nonDefaultValueNulls() {
            return state.includesAdded() ? com.fasterxml.jackson.annotation.Nulls.SET : com.fasterxml.jackson.annotation.Nulls.SKIP;
        }
        @Override public com.fasterxml.jackson.annotation.Nulls nonDefaultContentNulls() {
            return state.includesAdded() ? com.fasterxml.jackson.annotation.Nulls.SET : com.fasterxml.jackson.annotation.Nulls.SKIP;
        }
        @Override public com.fasterxml.jackson.annotation.JsonSetter.Value withOverrides(
            final com.fasterxml.jackson.annotation.JsonSetter.Value overrides) { throw new AssertionError("setter merge"); }
        @Override public boolean equals(final Object other) { throw new AssertionError("setter equals"); }
        @Override public int hashCode() { throw new AssertionError("setter hashCode"); }
    }

    private static void setterSlots(final Object mapper, final int version, final boolean defaults,
        final com.fasterxml.jackson.annotation.JsonSetter.Value setter, final String config) throws Exception {
        final Object overrides = cacheField(cacheField(mapper, config), "_configOverrides");
        if (defaults) {
            setCacheField(overrides, version == 2 ? "_defaultSetterInfo" : "_defaultNullHandling", setter);
        } else {
            final var values = new java.util.HashMap<Class<?>, Object>();
            for (final Class<?> type : List.of(String.class, String[].class)) {
                final Object override = version == 2 ? new com.fasterxml.jackson.databind.cfg.MutableConfigOverride()
                    : new tools.jackson.databind.cfg.MutableConfigOverride();
                setCacheField(override, version == 2 ? "_setterInfo" : "_nullHandling", setter);
                values.put(type, override);
            }
            setCacheField(overrides, "_overrides", values);
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void defaultSetterRetainingWriterVetoesWithoutCallbacks(final int version) throws Exception {
        setterWriterProbe(version, true, false);
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void perTypeSetterRetainingWriterVetoesWithoutCallbacks(final int version) throws Exception {
        setterWriterProbe(version, false, false);
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void standardAndNullSetterSlotsStayEligible(final int version) throws Exception {
        for (final boolean defaults : List.of(true, false)) {
            final Object mapper = mapper(version);
            try (var context = new GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("mapper", mapper);
                context.refresh();
                for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
                    setterSlots(mapper, version, defaults, com.fasterxml.jackson.annotation.JsonSetter.Value.construct(
                        com.fasterxml.jackson.annotation.Nulls.SKIP, com.fasterxml.jackson.annotation.Nulls.SET), config);
                    assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
                    assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
                    setterSlots(mapper, version, defaults, null, config);
                    assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
                    assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
                }
            }
        }
    }

    static void setterWriterProbe(final int version, final boolean defaults, final boolean mutate) throws Exception {
        final var state = new RetainedConfigurationWriter(version);
        final Object mapper = mapper(version);
        setterSlots(mapper, version, defaults, new RetainingSetter(state), "_deserializationConfig");
        assertEmptyMapperCaches(mapper, version);
        final Object retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, state.calls.get(), "inspection must not execute setter callbacks");
            assertEmptyMapperCaches(mapper, version);
            assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                final Object fresh = mapper(version);
                setterSlots(fresh, version, defaults, new RetainingSetter(new RetainedConfigurationWriter(version)),
                    "_deserializationConfig");
                final String input = "{\"selected\":null,\"contents\":[null]}";
                final var stale = (NullHandlingDecision) mapper.getClass().getMethod("readValue", String.class, Class.class)
                    .invoke(mapper, input, NullHandlingDecision.class);
                final var rebuilt = (NullHandlingDecision) fresh.getClass().getMethod("readValue", String.class, Class.class)
                    .invoke(fresh, input, NullHandlingDecision.class);
                assertEquals("initialized", stale.selected);
                assertNull(rebuilt.selected);
                assertEquals(0, stale.contents.length);
                assertArrayEquals(new String[] {null}, rebuilt.contents);
            }
            assertAll(() -> assertFalse(before, "setter retains a prefetched writer"),
                () -> assertFalse(after, "post-check must veto setter writer"));
        }
    }

    public static final class CallbackType2 extends com.fasterxml.jackson.databind.type.SimpleType {
        private static final long serialVersionUID = 1L;
        private final AtomicInteger calls;
        CallbackType2(final AtomicInteger calls) { super(String.class); this.calls = calls; }
        @Override public int containedTypeCount() { calls.incrementAndGet(); return 0; }
        @Override public com.fasterxml.jackson.databind.JavaType containedType(final int index) { calls.incrementAndGet(); return null; }
        @Override public boolean isContainerType() { calls.incrementAndGet(); return false; }
        @Override public boolean isReferenceType() { calls.incrementAndGet(); return false; }
        @Override public com.fasterxml.jackson.databind.JavaType getContentType() { calls.incrementAndGet(); return null; }
    }

    public static final class CallbackType3 extends tools.jackson.databind.type.SimpleType {
        private static final long serialVersionUID = 1L;
        private final AtomicInteger calls;
        CallbackType3(final AtomicInteger calls) { super(String.class); this.calls = calls; }
        @Override public int containedTypeCount() { calls.incrementAndGet(); return 0; }
        @Override public tools.jackson.databind.JavaType containedType(final int index) { calls.incrementAndGet(); return null; }
        @Override public boolean isContainerType() { calls.incrementAndGet(); return false; }
        @Override public boolean isReferenceType() { calls.incrementAndGet(); return false; }
        @Override public tools.jackson.databind.JavaType getContentType() { calls.incrementAndGet(); return null; }
    }

    @ParameterizedTest @CsvSource({"2,root", "3,root", "2,binding", "3,binding", "2,content", "3,content"})
    @SuppressWarnings("unchecked")
    void cachedJavaTypeSubclassVetoesBeforeAnyVirtualCall(final int version, final String location) throws Exception {
        final Object mapper = mapper(version);
        mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper, "\"old\"", String.class);
        final var roots = (java.util.Map<Object, Object>) cacheField(mapper, "_rootDeserializers");
        final Object codec = roots.values().iterator().next();
        if (version == 2) { ((com.fasterxml.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        else { ((tools.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        final var calls = new AtomicInteger();
        final Object custom = version == 2 ? new CallbackType2(calls) : new CallbackType3(calls);
        final Object key;
        if (location.equals("root")) { key = custom; }
        else if (version == 2) {
            key = location.equals("binding") ? ((com.fasterxml.jackson.databind.ObjectMapper) mapper).getTypeFactory()
                .constructCollectionType(List.class, String.class)
                : com.fasterxml.jackson.databind.type.ArrayType.construct((com.fasterxml.jackson.databind.JavaType) custom,
                    com.fasterxml.jackson.databind.type.TypeBindings.emptyBindings());
        } else {
            key = location.equals("binding") ? ((tools.jackson.databind.ObjectMapper) mapper).getTypeFactory()
                .constructCollectionType(List.class, String.class)
                : tools.jackson.databind.type.ArrayType.construct((tools.jackson.databind.JavaType) custom,
                    tools.jackson.databind.type.TypeBindings.emptyBindings());
        }
        if (location.equals("binding")) {
            ((Object[]) cacheField(cacheField(key, "_bindings"), "_types"))[0] = custom;
        }
        roots.put(key, codec);
        calls.set(0);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean before = guard(context).allows(request(PrebuiltComponent.class));
            final boolean after = guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class));
            assertAll(() -> assertEquals(0, calls.get(), "inspection must not execute JavaType overrides"),
                () -> assertFalse(before, "unknown JavaType implementation"), () -> assertFalse(after));
            assertSame(codec, roots.values().iterator().next());
            assertEquals(1, roots.size());
        }
    }

    @SuppressWarnings("removal")
    public static final class WriterHoldingConverter extends MappingJackson2HttpMessageConverter {
        private final com.fasterxml.jackson.databind.ObjectWriter retainedWriter;
        private final com.fasterxml.jackson.databind.ObjectReader retainedReader;
        private final AtomicInteger calls = new AtomicInteger();
        WriterHoldingConverter(final com.fasterxml.jackson.databind.ObjectMapper mapper, final boolean writer) {
            super(mapper);
            retainedWriter = writer ? mapper.writerFor(PrebuiltComponent.class) : null;
            retainedReader = writer ? null : mapper.readerFor(PrebuiltComponent.class);
        }
        @Override protected void writeInternal(final Object value, final java.lang.reflect.Type type,
            final org.springframework.http.HttpOutputMessage output) throws java.io.IOException {
            calls.incrementAndGet();
            retainedWriter.writeValue(output.getBody(), value);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void converterOwnedReaderOrWriterVetoesWithEmptyMapperCaches(final boolean writer) throws Exception {
        converterWriterProbe(writer, false);
    }

    static void converterWriterProbe(final boolean writer, final boolean mutate) throws Exception {
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final var converter = new WriterHoldingConverter(mapper, writer);
        mapper.clearCaches();
        assertEmptyMapperCaches(mapper, 2);
        assertNotNull(writer ? cacheField(cacheField(converter.retainedWriter, "_prefetch"), "valueSerializer")
            : cacheField(converter.retainedReader, "_rootDeserializer"));
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", converter);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, converter.calls.get(), "inspection must not execute converter");
            assertEmptyMapperCaches(mapper, 2);
            if (mutate && writer) {
                assertFalse(json(converter.retainedWriter, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(new com.fasterxml.jackson.databind.ObjectMapper(), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, "converter retains independent codecs"), () -> assertFalse(after));
        }
    }

    @SuppressWarnings("removal")
    public static class PassiveConverter extends MappingJackson2HttpMessageConverter {
        private final AtomicInteger calls = new AtomicInteger();
        PassiveConverter() { super(new com.fasterxml.jackson.databind.ObjectMapper()); }
        @Override protected void writeInternal(final Object value, final java.lang.reflect.Type type,
            final org.springframework.http.HttpOutputMessage output) {
            calls.incrementAndGet();
            throw new AssertionError("converter must not execute");
        }
    }
    public static final class ObjectHoldingConverter extends PassiveConverter {
        private final Object retained;
        ObjectHoldingConverter(final Object retained) { this.retained = retained; }
    }
    public static final class SerializableHoldingConverter extends PassiveConverter {
        private final java.io.Serializable retained;
        SerializableHoldingConverter(final java.io.Serializable retained) { this.retained = retained; }
    }
    public static final class GenericHoldingConverter<T> extends PassiveConverter {
        private final T retained;
        GenericHoldingConverter(final T retained) { this.retained = retained; }
    }
    public static final class ContainerHoldingConverter extends PassiveConverter {
        private final Object mapperRegistrations;
        ContainerHoldingConverter(final Object container) { mapperRegistrations = container; }
    }

    @ParameterizedTest @CsvSource({"2,serializer", "3,serializer", "2,writer", "3,writer"})
    void atomicReferenceOwnershipVetoesWithEmptyMapperCaches(final int version, final String kind) throws Exception {
        atomicReferenceOwnershipProbe(version, kind, false);
    }

    @ParameterizedTest @ValueSource(strings = {"optional-writer-2", "optional-writer-3", "optional-mapper-2",
        "optional-mapper-3", "package-serializer-2", "package-serializer-3", "factory-json-2", "factory-mapping-2"})
    void reviewedStaleSuccessHolesVetoWithoutCallbacks(final String scenario) throws Exception {
        reviewedStaleSuccessProbe(scenario, false);
    }

    static void reviewedStaleSuccessProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("3") ? 3 : 2;
        final Object retainedMapper = mapper(version);
        final Object writer = retainedMapper.getClass().getMethod("writerFor", Class.class)
            .invoke(retainedMapper, PrebuiltComponent.class);
        assertNotNull(cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
        final Object guarded;
        final Object holder;
        final com.fasterxml.jackson.core.JsonFactory factory;
        if (scenario.startsWith("optional-")) {
            guarded = mapper(version);
            holder = new CodecHoldingConverter(Optional.of(scenario.contains("writer") ? writer : retainedMapper));
            factory = null;
        } else if (scenario.startsWith("package-")) {
            guarded = version == 2 ? com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(
                new com.fasterxml.jackson.databind.module.SimpleModule().addSerializer(ModuleValue.class,
                    new com.fasterxml.jackson.databind.ser.extension.RetainingSerializer((com.fasterxml.jackson.databind.ObjectWriter) writer)))
                .build() : tools.jackson.databind.json.JsonMapper.builder().addModule(
                    new tools.jackson.databind.module.SimpleModule().addSerializer(ModuleValue.class,
                        new tools.jackson.databind.ser.extension.RetainingSerializer((tools.jackson.databind.ObjectWriter) writer)))
                    .build();
            holder = null;
            factory = null;
        } else {
            factory = scenario.contains("mapping") ? new com.fasterxml.jackson.databind.MappingJsonFactory()
                : new com.fasterxml.jackson.core.JsonFactory();
            guarded = new com.fasterxml.jackson.databind.ObjectMapper(factory);
            factory.setCodec((com.fasterxml.jackson.databind.ObjectMapper) retainedMapper);
            holder = null;
        }
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", guarded);
            if (holder != null) { context.getBeanFactory().registerSingleton("converter", holder); }
            context.refresh();
            assertEmptyMapperCaches(guarded, version);
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEmptyMapperCaches(guarded, version);
            if (mutate) {
                final String stale;
                if (factory != null) {
                    final var output = new java.io.StringWriter();
                    try (var generator = factory.createGenerator(output)) { generator.writeObject(new PrebuiltComponent()); }
                    stale = output.toString();
                } else {
                    stale = json(scenario.contains("mapper") ? retainedMapper : writer, new PrebuiltComponent());
                }
                assertEquals("{\"value\":\"old\"}", stale, "retained state still emits old JSON");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, scenario + " pre-check"), () -> assertFalse(after, scenario + " post-check"));
        }
    }

    private static Object reviewedOwnership(final Object retained, final String ownership) {
        return switch (ownership) {
            case "direct" -> retained;
            case "list" -> List.of(retained);
            case "optional" -> Optional.of(retained);
            default -> throw new IllegalArgumentException(ownership);
        };
    }

    @ParameterizedTest @CsvSource({"2,direct", "2,list", "2,optional", "3,direct", "3,list", "3,optional"})
    void reviewedRetainedGeneratorVetoesWithoutExecution(final int version, final String ownership) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "hidden mapper must be warmed");
        final var output = new java.io.StringWriter();
        final Object generator = version == 2
            ? ((com.fasterxml.jackson.databind.ObjectMapper) mapper).getFactory().createGenerator(output)
            : ((tools.jackson.databind.ObjectWriter) writer).createGenerator(output);
        final Object state = cacheField(generator, version == 2 ? "_objectCodec" : "_objectWriteContext");
        assertNotNull(state);
        if (version == 2) { assertSame(mapper, state); }
        else { assertNotNull(cacheField(state, "_knownSerializers")); }
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertTrue(guard(context).allows(change), "empty context control");
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(reviewedOwnership(generator, ownership)));
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "independently retained generator pre-check"),
                () -> assertFalse(after, "independently retained generator post-check"),
                () -> assertSame(state, cacheField(generator, version == 2 ? "_objectCodec" : "_objectWriteContext")),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")),
                () -> assertEquals("", output.toString()),
                () -> assertEquals(false, cacheField(generator, "_closed")));
        }
    }

    @ParameterizedTest @CsvSource({"2,bean", "2,direct", "2,list", "2,optional", "2,weak", "2,soft",
        "3,bean", "3,direct", "3,list", "3,optional", "3,weak", "3,soft",
        "2,singleton-list", "2,singleton-optional", "2,singleton-atomic", "2,singleton-map", "2,singleton-array",
        "3,singleton-list", "3,singleton-optional", "3,singleton-atomic", "3,singleton-map", "3,singleton-array"})
    void reviewedRetainedParserVetoesWithoutExecution(final int version, final String ownership) throws Exception {
        final Object mapper = mapper(version);
        final Object reader = mapper.getClass().getMethod("readerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object deserializer = cacheField(reader, "_rootDeserializer");
        assertNotNull(deserializer, "independent mapper must be warmed before parser creation");
        final Object parser = version == 2
            ? ((com.fasterxml.jackson.databind.ObjectMapper) mapper).createParser("{\"value\":\"old\",\"added\":\"new\"}")
            : ((tools.jackson.databind.ObjectMapper) mapper).createParser("{\"value\":\"old\",\"added\":\"new\"}");
        // Jackson 2 ReaderBasedJsonParser also declares an unused shadow _objectCodec field.
        final var stateField = version == 2
            ? com.fasterxml.jackson.core.json.JsonParserBase.class.getDeclaredField("_objectCodec")
            : tools.jackson.core.base.ParserMinimalBase.class.getDeclaredField("_objectReadContext");
        stateField.setAccessible(true);
        final Object state = stateField.get(parser);
        assertNotNull(state);
        if (version == 2) { assertSame(mapper, state); }
        else {
            assertSame(cacheField(cacheField(mapper, "_deserializationContexts"), "_cache"), cacheField(state, "_cache"));
        }
        final Object inputPointer = cacheField(parser, "_inputPtr");
        final Object tokenCount = cacheField(parser, "_tokenCount");
        assertNull(cacheField(parser, "_currToken"));
        final Object retained = switch (ownership) {
            case "bean", "direct" -> parser;
            case "list", "singleton-list" -> List.of(parser);
            case "optional", "singleton-optional" -> Optional.of(parser);
            case "singleton-atomic" -> new AtomicReference<>(parser);
            case "singleton-map" -> java.util.Map.of("parser", parser);
            case "singleton-array" -> new Object[] {parser};
            case "weak" -> new java.lang.ref.WeakReference<>(parser);
            case "soft" -> new java.lang.ref.SoftReference<>(parser);
            default -> throw new IllegalArgumentException(ownership);
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertTrue(guard(context).allows(change), "empty context control");
            context.getBeanFactory().registerSingleton("holder", ownership.equals("bean") || ownership.startsWith("singleton-")
                ? retained : new CodecHoldingConverter(retained));
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "independently retained parser pre-check"),
                () -> assertFalse(after, "independently retained parser post-check"),
                () -> assertSame(state, stateField.get(parser)),
                () -> assertSame(deserializer, cacheField(reader, "_rootDeserializer")),
                () -> assertEquals(inputPointer, cacheField(parser, "_inputPtr")),
                () -> assertEquals(tokenCount, cacheField(parser, "_tokenCount")),
                () -> assertNull(cacheField(parser, "_currToken")),
                () -> assertEquals(false, cacheField(parser, "_closed")));
        } finally {
            java.lang.ref.Reference.reachabilityFence(parser);
        }
    }

    @ParameterizedTest @CsvSource({"2,direct", "2,list", "2,optional", "3,direct", "3,list", "3,optional"})
    void reviewedMappingIteratorVetoesWithoutExecution(final int version, final String ownership) throws Exception {
        final Object mapper = mapper(version);
        final Object iterator = version == 2
            ? ((com.fasterxml.jackson.databind.ObjectMapper) mapper).readerFor(PrebuiltComponent.class).readValues("{\"value\":\"old\"}")
            : ((tools.jackson.databind.ObjectMapper) mapper).readerFor(PrebuiltComponent.class).readValues("{\"value\":\"old\"}");
        final Object deserializer = cacheField(iterator, "_deserializer");
        final Object readerContext = cacheField(iterator, "_context");
        final Object state = cacheField(iterator, "_state");
        assertNotNull(deserializer);
        assertNotNull(readerContext);
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        assertEmptyMapperCaches(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertTrue(guard(context).allows(change), "empty context control");
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(reviewedOwnership(iterator, ownership)));
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "retained mapping iterator pre-check"),
                () -> assertFalse(after, "retained mapping iterator post-check"),
                () -> assertSame(deserializer, cacheField(iterator, "_deserializer")),
                () -> assertSame(readerContext, cacheField(iterator, "_context")),
                () -> assertEquals(state, cacheField(iterator, "_state")));
            assertEmptyMapperCaches(mapper, version);
        }
    }

    @ParameterizedTest @CsvSource({"2,weak,direct", "2,weak,list", "2,weak,optional", "2,soft,direct", "2,soft,list", "2,soft,optional",
        "3,weak,direct", "3,weak,list", "3,weak,optional", "3,soft,direct", "3,soft,list", "3,soft,optional"})
    void reviewedReferenceWriterVetoesWithoutAccessors(final int version, final String kind, final String ownership) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        final java.lang.ref.Reference<Object> reference = kind.equals("weak")
            ? new java.lang.ref.WeakReference<>(writer) : new java.lang.ref.SoftReference<>(writer);
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(reviewedOwnership(reference, ownership)));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "reference retains prefetched writer pre-check"),
                () -> assertFalse(after, "reference retains prefetched writer post-check"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(mapper, version);
        } finally {
            java.lang.ref.Reference.reachabilityFence(writer);
        }
    }

    @ParameterizedTest @CsvSource({"weak,direct", "weak,list", "weak,optional", "soft,direct", "soft,list", "soft,optional",
        "phantom,direct", "phantom,list", "phantom,optional"})
    void reviewedOpaqueReferencesVetoWithoutCallbacks(final String kind, final String ownership) throws Exception {
        final Object reference = switch (kind) {
            case "weak" -> new java.lang.ref.WeakReference<Object>(null) {
                @Override public Object get() { throw new AssertionError("reference get"); }
                @Override public void clear() { throw new AssertionError("reference clear"); }
                @Override public boolean enqueue() { throw new AssertionError("reference enqueue"); }
            };
            case "soft" -> new java.lang.ref.SoftReference<Object>(null) {
                @Override public Object get() { throw new AssertionError("reference get"); }
                @Override public void clear() { throw new AssertionError("reference clear"); }
                @Override public boolean enqueue() { throw new AssertionError("reference enqueue"); }
            };
            case "phantom" -> new java.lang.ref.PhantomReference<>(new Object(), new java.lang.ref.ReferenceQueue<>());
            default -> throw new IllegalArgumentException(kind);
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(reviewedOwnership(reference, ownership)));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "opaque reference pre-check"), () -> assertFalse(after, "opaque reference post-check"));
        }
    }

    @ParameterizedTest @CsvSource({"weak,true", "weak,false", "soft,true", "soft,false"})
    void reviewedExactReferenceWithoutRetainedCodecRemainsEligible(final String kind, final boolean empty) throws Exception {
        final Object mapper = empty ? null : new com.fasterxml.jackson.databind.ObjectMapper();
        final Object reference = kind.equals("weak") ? new java.lang.ref.WeakReference<>(mapper) : new java.lang.ref.SoftReference<>(mapper);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(reference));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)), () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        } finally {
            java.lang.ref.Reference.reachabilityFence(mapper);
        }
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void converterRetainedStockFactoryVetoesWithoutCodecAccess(final boolean mapping, final boolean optional) throws Exception {
        final var retainedMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final var writer = retainedMapper.writerFor(PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must warm the hidden mapper");
        final com.fasterxml.jackson.core.JsonFactory factory = mapping
            ? new com.fasterxml.jackson.databind.MappingJsonFactory(retainedMapper)
            : new com.fasterxml.jackson.core.JsonFactory(retainedMapper);
        assertSame(retainedMapper, cacheField(factory, "_objectCodec"));
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertTrue(guard(context).allows(change), "empty context control");
            context.getBeanFactory().registerSingleton("converter",
                new CodecHoldingConverter(optional ? Optional.of(factory) : factory));
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "independently retained factory pre-check"),
                () -> assertFalse(after, "independently retained factory post-check"),
                () -> assertSame(retainedMapper, cacheField(factory, "_objectCodec")),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"setter-2", "builder-2", "builder-3"})
    void customRecyclerPoolRetainingWriterVetoesWithoutCallbacks(final String scenario) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final Object retainedMapper = mapper(version);
        final Object writer = retainedMapper.getClass().getMethod("writerFor", Class.class)
            .invoke(retainedMapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must retain a prefetched property table");
        final var calls = new AtomicInteger();
        final Object pool;
        final Object mapper;
        if (version == 2) {
            final var custom = new com.fasterxml.jackson.core.util.RecyclerPool<com.fasterxml.jackson.core.util.BufferRecycler>() {
                private static final long serialVersionUID = 1L;
                private final Object retained = writer;
                @Override public com.fasterxml.jackson.core.util.BufferRecycler acquirePooled() {
                    calls.incrementAndGet(); throw new AssertionError("pool acquire: " + retained.getClass());
                }
                @Override public void releasePooled(final com.fasterxml.jackson.core.util.BufferRecycler recycler) {
                    calls.incrementAndGet(); throw new AssertionError("pool release");
                }
                @Override public boolean clear() { calls.incrementAndGet(); throw new AssertionError("pool clear"); }
                @Override public int pooledCount() { calls.incrementAndGet(); throw new AssertionError("pool count"); }
            };
            pool = custom;
            final var factory = scenario.startsWith("setter") ? new com.fasterxml.jackson.core.JsonFactory().setRecyclerPool(custom)
                : com.fasterxml.jackson.core.JsonFactory.builder().recyclerPool(custom).build();
            mapper = new com.fasterxml.jackson.databind.ObjectMapper(factory);
        } else {
            final var custom = new tools.jackson.core.util.RecyclerPool<tools.jackson.core.util.BufferRecycler>() {
                private static final long serialVersionUID = 1L;
                private final Object retained = writer;
                @Override public tools.jackson.core.util.BufferRecycler acquirePooled() {
                    calls.incrementAndGet(); throw new AssertionError("pool acquire: " + retained.getClass());
                }
                @Override public void releasePooled(final tools.jackson.core.util.BufferRecycler recycler) {
                    calls.incrementAndGet(); throw new AssertionError("pool release");
                }
                @Override public boolean clear() { calls.incrementAndGet(); throw new AssertionError("pool clear"); }
                @Override public int pooledCount() { calls.incrementAndGet(); throw new AssertionError("pool count"); }
            };
            pool = custom;
            mapper = tools.jackson.databind.json.JsonMapper.builder(tools.jackson.core.json.JsonFactory.builder()
                .recyclerPool(custom).build()).build();
        }
        final Object factory = cacheField(mapper, version == 2 ? "_jsonFactory" : "_streamFactory");
        assertSame(pool, cacheField(factory, "_recyclerPool"));
        assertSame(writer, cacheField(pool, "retained"));
        assertEmptyMapperCaches(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "unverified recycler pool pre-check"),
                () -> assertFalse(after, "unverified recycler pool post-check"),
                () -> assertEquals(0, calls.get(), "no pool callbacks may execute"),
                () -> assertSame(pool, cacheField(factory, "_recyclerPool")),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")));
            assertEmptyMapperCaches(mapper, version);
        }
    }

    private static final class RetainingErrorReport2 extends com.fasterxml.jackson.core.ErrorReportConfiguration {
        private static final long serialVersionUID = 1L;
        private final com.fasterxml.jackson.databind.ObjectWriter retained = new com.fasterxml.jackson.databind.ObjectMapper()
            .writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        RetainingErrorReport2() { super(256, 256); }
        @Override public int getMaxErrorTokenLength() { calls.incrementAndGet(); throw new AssertionError("error reporter callback"); }
        @Override public int getMaxRawContentLength() { calls.incrementAndGet(); throw new AssertionError("error reporter callback"); }
    }

    private static final class RetainingErrorReport3 extends tools.jackson.core.ErrorReportConfiguration {
        private static final long serialVersionUID = 1L;
        private final transient tools.jackson.databind.ObjectWriter retained = tools.jackson.databind.json.JsonMapper.builder().build()
            .writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        RetainingErrorReport3() { super(256, 256); }
        @Override public int getMaxErrorTokenLength() { calls.incrementAndGet(); throw new AssertionError("error reporter callback"); }
        @Override public int getMaxRawContentLength() { calls.incrementAndGet(); throw new AssertionError("error reporter callback"); }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void errorReportConfigurationRequiresExactStockTypeWithoutInvocation(final int version, final boolean stock) throws Exception {
        final Object configuration;
        final Object mapper;
        if (version == 2) {
            final var report = stock ? com.fasterxml.jackson.core.ErrorReportConfiguration.builder().maxErrorTokenLength(128).build()
                : new RetainingErrorReport2();
            configuration = report;
            mapper = new com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
                .errorReportConfiguration(report).build());
        } else {
            final var report = stock ? tools.jackson.core.ErrorReportConfiguration.builder().maxErrorTokenLength(128).build()
                : new RetainingErrorReport3();
            configuration = report;
            mapper = tools.jackson.databind.json.JsonMapper.builder(tools.jackson.core.json.JsonFactory.builder()
                .errorReportConfiguration(report).build()).build();
        }
        final Object factory = cacheField(mapper, version == 2 ? "_jsonFactory" : "_streamFactory");
        assertSame(configuration, cacheField(factory, "_errorReportConfiguration"));
        final Object writer = stock ? null : cacheField(configuration, "retained");
        final Object serializer = stock ? null : cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        if (!stock) { assertNotNull(serializer, "fixture must retain a prefetched property table"); }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertEquals(stock, before, "error-report configuration pre-check"),
                () -> assertEquals(stock, after, "error-report configuration post-check"),
                () -> assertSame(configuration, cacheField(factory, "_errorReportConfiguration")),
                () -> {
                    if (!stock) {
                        assertEquals(0, ((AtomicInteger) cacheField(configuration, "calls")).get(), "no error reporter callbacks");
                        assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
                    }
                });
        }
    }

    private static final class RetainingBufferRecycler3 extends tools.jackson.core.util.BufferRecycler {
        private final tools.jackson.databind.ObjectWriter retained = tools.jackson.databind.json.JsonMapper.builder().build()
            .writerFor(PrebuiltComponent.class);
        private final AtomicInteger calls = new AtomicInteger();
        @Override public byte[] allocByteBuffer(final int index, final int minimum) {
            calls.incrementAndGet(); throw new AssertionError("recycler allocation callback");
        }
        @Override public char[] allocCharBuffer(final int index, final int minimum) {
            calls.incrementAndGet(); throw new AssertionError("recycler allocation callback");
        }
        @Override public void releaseToPool() { calls.incrementAndGet(); throw new AssertionError("recycler release callback"); }
    }

    @ParameterizedTest @ValueSource(strings = {"empty", "stock", "retaining"})
    void exactRecyclerPoolValidatesContentsWithoutCallbacks(final String kind) throws Exception {
        final var pool = tools.jackson.core.util.JsonRecyclerPools.ConcurrentDequePool.construct();
        final var mapper = tools.jackson.databind.json.JsonMapper.builder(tools.jackson.core.json.JsonFactory.builder()
            .recyclerPool(pool).build()).build();
        final var recycler = kind.equals("retaining") ? new RetainingBufferRecycler3() : new tools.jackson.core.util.BufferRecycler();
        if (!kind.equals("empty")) { pool.releasePooled(recycler); }
        final Object contents = cacheField(pool, "pool");
        final Object[] snapshot = ((java.util.Deque<?>) contents).toArray();
        final Object writer = kind.equals("retaining") ? ((RetainingBufferRecycler3) recycler).retained : null;
        final Object serializer = writer == null ? null : cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        if (writer != null) { assertNotNull(serializer, "fixture must retain a prefetched property table"); }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertEquals(!kind.equals("retaining"), before, "pooled recycler pre-check"),
                () -> assertEquals(!kind.equals("retaining"), after, "pooled recycler post-check"),
                () -> assertSame(contents, cacheField(pool, "pool")),
                () -> assertArrayEquals(snapshot, ((java.util.Deque<?>) contents).toArray()),
                () -> {
                    if (writer != null) {
                        assertEquals(0, ((RetainingBufferRecycler3) recycler).calls.get(), "no recycler callbacks");
                        assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
                    }
                });
        }
    }

    private static final class State {
        private final Object stockPool;
        private final Object retained;
        State(final Object stockPool, final Object retained) {
            this.stockPool = stockPool;
            this.retained = retained;
        }
    }

    private static Object recyclerOwnership(final Object retained, final String ownership) {
        return switch (ownership) {
            case "bean" -> retained;
            case "direct" -> new CodecHoldingConverter(retained);
            case "optional" -> new CodecHoldingConverter(Optional.of(retained));
            case "list" -> new CodecHoldingConverter(List.of(retained));
            case "nested" -> new CodecHoldingConverter(Optional.of(new AtomicReference<>(java.util.Map.of("held", retained))));
            case "state-bean" -> new State(null, retained);
            case "state-converter" -> new CodecHoldingConverter(new State(null, retained));
            default -> throw new IllegalArgumentException(ownership);
        };
    }

    @ParameterizedTest @CsvSource({"pool,bean", "pool,direct", "pool,optional", "pool,list", "pool,nested",
        "recycler,bean", "recycler,direct", "recycler,optional", "recycler,list", "recycler,nested",
        "report-2,bean", "report-2,direct", "report-2,optional", "report-2,list", "report-2,nested",
        "report-3,bean", "report-3,direct", "report-3,optional", "report-3,list", "report-3,nested",
        "pool,state-bean", "pool,state-converter", "recycler,state-bean", "recycler,state-converter",
        "report-2,state-bean", "report-2,state-converter", "report-3,state-bean", "report-3,state-converter"})
    void independentlyOwnedRecyclerStateVetoesWithoutCallbacks(final String kind, final String ownership) throws Exception {
        final Object retained;
        final Object writer;
        final AtomicInteger calls;
        final var recycler = new RetainingBufferRecycler3();
        final var pool = tools.jackson.core.util.JsonRecyclerPools.ConcurrentDequePool.construct();
        pool.releasePooled(recycler);
        if (kind.startsWith("report")) {
            retained = kind.endsWith("2") ? new RetainingErrorReport2() : new RetainingErrorReport3();
            writer = cacheField(retained, "retained");
            calls = (AtomicInteger) cacheField(retained, "calls");
        } else {
            retained = kind.equals("pool") ? pool : recycler;
            writer = recycler.retained;
            calls = recycler.calls;
        }
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must retain a prefetched property table");
        final Object contents = cacheField(pool, "pool");
        final Object[] snapshot = ((java.util.Deque<?>) contents).toArray();
        final var servingMapper = mapper(3);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", servingMapper);
            context.getBeanFactory().registerSingleton("holder", recyclerOwnership(retained, ownership));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "independent recycler/error-report state pre-check"),
                () -> assertFalse(after, "independent recycler/error-report state post-check"),
                () -> assertEquals(0, calls.get(), "no recycler or error-report callbacks"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")),
                () -> assertSame(contents, cacheField(pool, "pool")),
                () -> assertArrayEquals(snapshot, ((java.util.Deque<?>) contents).toArray()),
                () -> assertEmptyMapperCaches(servingMapper, 3));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"bean", "direct", "optional", "list", "nested", "state-bean", "state-converter"})
    void independentlyOwnedStockRecyclerStateRemainsEligible(final String ownership) throws Exception {
        final var empty = tools.jackson.core.util.JsonRecyclerPools.ConcurrentDequePool.construct();
        final var populated = tools.jackson.core.util.JsonRecyclerPools.ConcurrentDequePool.construct();
        populated.releasePooled(new tools.jackson.core.util.BufferRecycler());
        final Object[] stock = {empty, populated, cacheField(new com.fasterxml.jackson.core.JsonFactory(), "_recyclerPool"),
            new com.fasterxml.jackson.core.util.BufferRecycler(), new tools.jackson.core.util.BufferRecycler(),
            com.fasterxml.jackson.core.ErrorReportConfiguration.builder().maxErrorTokenLength(128).build(),
            tools.jackson.core.ErrorReportConfiguration.builder().maxErrorTokenLength(128).build()};
        try (var context = new GenericApplicationContext()) {
            for (int index = 0; index < stock.length; index++) {
                context.getBeanFactory().registerSingleton("holder" + index, recyclerOwnership(stock[index], ownership));
            }
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "stock ownership pre-check"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "stock ownership post-check"),
                () -> assertEquals(0, ((java.util.Deque<?>) cacheField(empty, "pool")).size()),
                () -> assertEquals(1, ((java.util.Deque<?>) cacheField(populated, "pool")).size()));
        }
    }

    @ParameterizedTest @CsvSource({"2,false,list", "2,true,list", "3,false,list", "3,true,list",
        "2,false,map-key", "2,true,map-key", "3,false,map-key", "3,true,map-key",
        "2,false,map-value", "2,true,map-value", "3,false,map-value", "3,true,map-value",
        "2,false,array", "2,true,array", "3,false,array", "3,true,array",
        "2,false,optional", "2,true,optional", "3,false,optional", "3,true,optional",
        "2,false,atomic", "2,true,atomic", "3,false,atomic", "3,true,atomic"})
    void rootOwnershipContainerInspectsApplicationHolder(final int version, final boolean converter,
        final String kind) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, converter, writer -> {
            final var state = new State(null, writer);
            return switch (kind) {
                case "list" -> List.of(state);
                case "map-key" -> java.util.Map.of(state, "held");
                case "map-value" -> java.util.Map.of("held", state);
                case "array" -> new Object[] {state};
                case "optional" -> Optional.of(state);
                case "atomic" -> new AtomicReference<>(state);
                default -> throw new IllegalArgumentException(kind);
            };
        });
    }

    @ParameterizedTest @CsvSource({"2,false,false", "2,true,false", "3,false,false", "3,true,false",
        "2,false,true", "2,true,true", "3,false,true", "3,true,true"})
    void frameworkPropertyValueRetainingWriterVetoes(final int version, final boolean converter,
        final boolean nested) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, converter, writer -> {
            final var property = new org.springframework.beans.PropertyValue("writer", writer);
            return nested ? new State(null, property) : property;
        });
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void bootstrapEntryCannotHideSecondApplicationHolder(final int version, final boolean converter) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, converter, writer -> new State(null,
            new java.util.AbstractMap.SimpleImmutableEntry<>("held", new State(null, writer))));
    }

    @ParameterizedTest @CsvSource({"2,attribute", "3,attribute", "2,constructor", "3,constructor"})
    void springMetadataSingletonRetainingWriterVetoes(final int version, final String kind) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, writer -> kind.equals("attribute")
            ? new org.springframework.beans.BeanMetadataAttribute("writer", writer)
            : new org.springframework.beans.factory.config.ConstructorArgumentValues.ValueHolder(writer));
    }

    @ParameterizedTest @CsvSource({"2,stamped", "3,stamped", "2,markable", "3,markable"})
    void atomicTupleSingletonRetainingWriterVetoes(final int version, final String kind) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, writer -> kind.equals("stamped")
            ? new java.util.concurrent.atomic.AtomicStampedReference<>(writer, 0)
            : new java.util.concurrent.atomic.AtomicMarkableReference<>(writer, false));
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void atomicArraySingletonRetainingWriterVetoes(final int version) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false,
            writer -> new java.util.concurrent.atomic.AtomicReferenceArray<>(new Object[] {writer}));
    }

    @ParameterizedTest @CsvSource({"2,attribute", "3,attribute", "2,constructor", "3,constructor"})
    void outerSpringMetadataSingletonRetainingWriterVetoes(final int version, final String kind) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, writer -> {
            if (kind.equals("constructor")) {
                final var arguments = new org.springframework.beans.factory.config.ConstructorArgumentValues();
                arguments.addGenericArgumentValue(writer);
                return arguments;
            }
            final var attributes = new org.springframework.beans.BeanMetadataAttributeAccessor();
            attributes.setAttribute("writer", writer);
            return attributes;
        });
    }

    @ParameterizedTest @ValueSource(strings = {"attribute", "constructor"})
    void exactOuterSpringMetadataWithScalarValuesRemainsEligible(final String kind) throws Exception {
        final Object metadata;
        if (kind.equals("constructor")) {
            final var arguments = new org.springframework.beans.factory.config.ConstructorArgumentValues();
            arguments.addGenericArgumentValue("scalar");
            arguments.addIndexedArgumentValue(0, "scalar");
            metadata = arguments;
        } else {
            final var attributes = new org.springframework.beans.BeanMetadataAttributeAccessor();
            attributes.setAttribute("scalar", "value");
            metadata = attributes;
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("metadata", metadata);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"attribute", "constructor"})
    void outerSpringMetadataSubclassesVetoWithoutInvokingGetters(final String kind) throws Exception {
        final Object metadata = kind.equals("attribute")
            ? new org.springframework.beans.BeanMetadataAttributeAccessor() {
                private static final long serialVersionUID = 1L;
                @Override public Object getAttribute(final String name) { throw new AssertionError("attribute getter"); }
            }
            : new org.springframework.beans.factory.config.ConstructorArgumentValues() {
                @Override public java.util.List<ValueHolder> getGenericArgumentValues() {
                    throw new AssertionError("argument getter");
                }
            };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("metadata", metadata);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void springProxyCannotHideApplicationHolderRetainingWriter(final int version, final boolean cglib) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, writer -> {
            final var factory = new org.springframework.aop.framework.ProxyFactory(new ProxyWriterHolder(writer));
            factory.setProxyTargetClass(cglib);
            if (!cglib) { factory.setInterfaces(ApplicationMapperFacade.class); }
            factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
                throw new AssertionError("proxy advice must not execute");
            });
            return factory.getProxy();
        });
    }

    public static class ProxyWriterHolder {
        private final Object retained;
        ProxyWriterHolder(final Object retained) { this.retained = retained; }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void unproxiedApplicationWriterHolderStillVetoes(final int version) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, ProxyWriterHolder::new);
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void completedFutureSingletonRetainingWriterVetoes(final int version) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, java.util.concurrent.CompletableFuture::completedFuture);
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void singletonSupplierRetainingWriterVetoes(final int version) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false,
            writer -> org.springframework.util.function.SingletonSupplier.of(writer));
    }

    @ParameterizedTest @ValueSource(strings = {"instance", "default", "subclass"})
    void singletonSupplierOpaqueStateVetoesWithoutExecution(final String kind) throws Exception {
        final java.util.function.Supplier<Object> supplier = () -> { throw new AssertionError("supplier callback"); };
        final Object holder = switch (kind) {
            case "instance" -> org.springframework.util.function.SingletonSupplier.of(supplier);
            case "default" -> new org.springframework.util.function.SingletonSupplier<>((Object) null, supplier);
            case "subclass" -> new org.springframework.util.function.SingletonSupplier<>("scalar", null) {
                @Override public String get() { throw new AssertionError("subclass callback"); }
            };
            default -> throw new IllegalArgumentException(kind);
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", holder);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @Test
    void singletonSupplierScalarInstanceRemainsEligible() throws Exception {
        final Object holder = org.springframework.util.function.SingletonSupplier.of("scalar");
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", holder);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)),
                () -> assertEquals("scalar", cacheField(holder, "singletonInstance")));
        }
    }

    @Test
    void intrinsicScalarSingletonsRemainEligible() throws Exception {
        try (var context = new GenericApplicationContext()) {
            final Object[] scalars = {"value", Integer.valueOf(1), Long.valueOf(1), Short.valueOf((short) 1),
                Byte.valueOf((byte) 1), Float.valueOf(1), Double.valueOf(1), Boolean.TRUE, Character.valueOf('x'),
                PrebuiltComponent.class};
            for (int index = 0; index < scalars.length; index++) {
                context.getBeanFactory().registerSingleton("scalar" + index, scalars[index]);
            }
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    public static class ScalarFacade implements ApplicationMapperFacade {
        private final String value = "scalar";
        @Override public String writeValueAsString(final Object input) { return value; }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void standaloneAdvisorCannotHideRetainedWriter(final int version) throws Exception {
        final var calls = new AtomicInteger();
        try {
            assertRetainedWriterOwnershipVetoes(version, false, writer ->
                new org.springframework.aop.support.DefaultPointcutAdvisor(
                    (org.aopalliance.intercept.MethodInterceptor) invocation -> {
                        calls.incrementAndGet();
                        return json(writer, invocation.getArguments()[0]);
                    }));
        } finally {
            assertEquals(0, calls.get(), "standalone advice must not execute");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void standaloneScannerCannotHideWriterRetainingFilter(final int version) throws Exception {
        final var calls = new AtomicInteger();
        try {
            assertRetainedWriterOwnershipVetoes(version, false, writer -> {
                final var scanner = new org.apache.tomcat.util.scan.StandardJarScanner();
                scanner.setJarScanFilter((type, name) -> {
                    calls.incrementAndGet();
                    throw new AssertionError("filter callback: " + writer.getClass());
                });
                return scanner;
            });
        } finally {
            assertEquals(0, calls.get(), "scanner filter must not execute");
        }
    }

    @Test
    void standaloneStockScannerRemainsEligible() throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("scanner", new org.apache.tomcat.util.scan.StandardJarScanner());
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @Test
    void standaloneScannerFilterSubclassVetoesWithoutCallbacks() throws Exception {
        final var scanner = new org.apache.tomcat.util.scan.StandardJarScanner();
        scanner.setJarScanFilter(new org.apache.tomcat.util.scan.StandardJarScanFilter() {
            @Override public boolean check(final org.apache.tomcat.JarScanType type, final String name) {
                throw new AssertionError("subclass filter callback");
            }
        });
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("scanner", scanner);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    private static final class InProgressBeanFactory extends org.springframework.beans.factory.support.DefaultListableBeanFactory {
        private static final long serialVersionUID = 1L;
        void start(final AtomicInteger calls) {
            beforeSingletonCreation("inProgress");
            addSingletonFactory("inProgress", () -> {
                calls.incrementAndGet();
                return "early-reference";
            });
        }
        void finish() {
            removeSingleton("inProgress");
            afterSingletonCreation("inProgress");
        }
    }

    @Test
    void inProgressSingletonVetoesWithoutResolvingEarlyReference() throws Exception {
        final var factory = new InProgressBeanFactory();
        final var calls = new AtomicInteger();
        try (var context = new GenericApplicationContext(factory)) {
            context.refresh();
            factory.start(calls);
            try {
                assertTrue(List.of(factory.getSingletonNames()).contains("inProgress"));
                final var change = getterRequest(addedGetterBytes());
                final boolean before = guard(context).allows(change);
                final boolean after = guard(context).allowsAfterRedefinition(change);
                assertAll(() -> assertEquals(0, calls.get(), "must not resolve early singleton reference"),
                    () -> assertFalse(before, "unresolved singleton pre-check"),
                    () -> assertFalse(after, "unresolved singleton post-check"));
            } finally {
                factory.finish();
            }
        }
    }

    @org.springframework.boot.SpringBootConfiguration(proxyBeanMethods = false)
    @org.springframework.boot.autoconfigure.ImportAutoConfiguration(
        org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration.class)
    public static class ReportAutoConfiguredApplication { }

    @Test
    void populatedStockBootReportWithoutMapperRemainsEligible() throws Exception {
        final var application = new org.springframework.boot.SpringApplication(ReportAutoConfiguredApplication.class);
        application.setWebApplicationType(org.springframework.boot.WebApplicationType.NONE);
        application.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        application.setRegisterShutdownHook(false);
        try (var context = application.run()) {
            final Object report = context.getBeanFactory().getSingleton("autoConfigurationReport");
            assertNotNull(report);
            assertFalse(((java.util.Map<?, ?>) cacheField(report, "outcomes")).isEmpty(), "startup must populate report");
            for (final String name : context.getBeanFactory().getSingletonNames()) {
                final Object bean = context.getBeanFactory().getSingleton(name);
                assertFalse(bean instanceof com.fasterxml.jackson.databind.ObjectMapper
                    || bean instanceof tools.jackson.databind.ObjectMapper, "no mapper control: " + name);
            }
            final var change = getterRequest(addedGetterBytes());
            final var policy = JacksonEnhancedRedefinitionPolicy.guard(context.getClassLoader(), () -> context, ignored -> true);
            assertAll(() -> assertTrue(policy.allows(change), "populated stock report pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "populated stock report post-check"));
        }
    }

    @ParameterizedTest @CsvSource({"2,condition", "3,condition", "2,outcome", "3,outcome", "2,outcomes", "3,outcomes"})
    void populatedReportCustomNodesRetainingWriterVetoWithoutCallbacks(final int version, final String kind) throws Exception {
        final var calls = new AtomicInteger();
        try {
            assertRetainedWriterOwnershipVetoes(version, false, writer -> {
                try {
                    final var constructor = org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport.class
                        .getDeclaredConstructor();
                    constructor.setAccessible(true);
                    final Object report = constructor.newInstance();
                    final org.springframework.context.annotation.Condition condition = (context, metadata) -> {
                        calls.incrementAndGet();
                        throw new AssertionError("condition callback: " + writer.getClass());
                    };
                    final var outcome = kind.equals("outcome")
                        ? new org.springframework.boot.autoconfigure.condition.ConditionOutcome(true, "match") {
                            private final Object retained = writer;
                            @Override public String getMessage() {
                                calls.incrementAndGet();
                                throw new AssertionError("outcome callback: " + retained.getClass());
                            }
                        } : org.springframework.boot.autoconfigure.condition.ConditionOutcome.match();
                    final var outcomes = kind.equals("outcomes")
                        ? new org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport.ConditionAndOutcomes() {
                            private final Object retained = writer;
                            @Override public java.util.Iterator<org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport.ConditionAndOutcome>
                                iterator() {
                                calls.incrementAndGet();
                                throw new AssertionError("report iterator: " + retained.getClass());
                            }
                        } : new org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport.ConditionAndOutcomes();
                    final var stockCondition = Class.forName("org.springframework.boot.autoconfigure.condition.OnPropertyCondition")
                        .getDeclaredConstructor();
                    stockCondition.setAccessible(true);
                    outcomes.add(kind.equals("condition") ? condition
                        : (org.springframework.context.annotation.Condition) stockCondition.newInstance(), outcome);
                    final var entries = new java.util.TreeMap<String, Object>();
                    entries.put("retained", outcomes);
                    setCacheField(report, "outcomes", entries);
                    return report;
                } catch (final Exception failure) {
                    throw new IllegalStateException(failure);
                }
            });
        } finally {
            assertEquals(0, calls.get(), "report and condition callbacks must not execute");
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void scalarProxyTargetCannotHideAdvisorRetainingWriter(final int version, final boolean cglib) throws Exception {
        final var calls = new AtomicInteger();
        try {
            assertRetainedWriterOwnershipVetoes(version, false, writer -> {
                final var factory = new org.springframework.aop.framework.ProxyFactory(new ScalarFacade());
                factory.setProxyTargetClass(cglib);
                if (!cglib) { factory.setInterfaces(ApplicationMapperFacade.class); }
                factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
                    calls.incrementAndGet();
                    return json(writer, invocation.getArguments()[0]);
                });
                return factory.getProxy();
            });
        } finally {
            assertEquals(0, calls.get(), "inspection must not execute advisor advice");
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    @SuppressWarnings("removal")
    void springHandlerWithExternalFactoryRetainingSerializerVetoes(final int version, final String config) throws Exception {
        final Object source = mapper(version);
        final Object writer = source.getClass().getMethod("writerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer);
        assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()));
        final byte[] changed = addedGetterBytes();
        final Class<?> freshType = new ClassLoader(PrebuiltComponent.class.getClassLoader()) {
            Class<?> defineFreshType() { return defineClass(PrebuiltComponent.class.getName(), changed, 0, changed.length); }
        }.defineFreshType();
        assertTrue(json(mapper(version), freshType.getConstructor().newInstance()).contains("\"added\":null"));
        final var calls = new AtomicInteger();
        final var external = new org.springframework.beans.factory.support.DefaultListableBeanFactory() {
            private final Object retained = serializer;
            @Override public <T> T createBean(final Class<T> type) {
                calls.incrementAndGet();
                return type.cast(retained);
            }
        };
        final Object handler;
        if (version == 2) {
            handler = new org.springframework.http.converter.json.SpringHandlerInstantiator(external);
        } else {
            final var constructor = Class.forName("org.springframework.boot.jackson.autoconfigure.SpringBeanHandlerInstantiator")
                .getDeclaredConstructor(org.springframework.beans.factory.config.AutowireCapableBeanFactory.class);
            constructor.setAccessible(true);
            handler = constructor.newInstance(external);
        }
        final Object mapper = mapper(version);
        configureHandlerInstantiator(mapper, version, config, handler);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(changed);
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "external handler factory pre-check"),
                () -> assertFalse(after, "external handler factory post-check"),
                () -> assertEquals(0, calls.get(), "inspection must not call createBean"),
                () -> assertSame(serializer, cacheField(external, "retained")),
                () -> assertEmptyMapperCaches(mapper, version));
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    public static class ServletConfiguration {
        @org.springframework.context.annotation.Bean
        public org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory tomcatServletWebServerFactory() {
            return new org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory(0);
        }
    }

    private static void configureHandlerInstantiator(final Object mapper, final int version, final String config,
        final Object handler) throws Exception {
        final Object configuration = cacheField(mapper, "_" + config + "Config");
        final Object base = cacheField(configuration, "_base");
        final Class<?> handlerType = version == 2 ? com.fasterxml.jackson.databind.cfg.HandlerInstantiator.class
            : tools.jackson.databind.cfg.HandlerInstantiator.class;
        setCacheField(configuration, "_base", base.getClass().getMethod(version == 2 ? "withHandlerInstantiator" : "with",
            handlerType).invoke(base, handler));
    }

    @Test
    void stockBootServletContextWithoutMapperRemainsEligible() throws Exception {
        final var application = new org.springframework.boot.SpringApplication(ServletConfiguration.class);
        application.setWebApplicationType(org.springframework.boot.WebApplicationType.SERVLET);
        application.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        application.setRegisterShutdownHook(false);
        try (var context = application.run()) {
            assertEmptyStockAutoConfigurationReport(context);
            final var beans = new java.util.LinkedHashMap<String, String>();
            for (final String name : context.getBeanFactory().getSingletonNames()) {
                beans.put(name, context.getBeanFactory().getSingleton(name).getClass().getName());
            }
            final Object attributes = context.getBeanFactory().getSingleton("contextAttributes");
            if (attributes instanceof java.util.Map<?, ?> map) {
                for (final var entry : map.entrySet()) {
                    beans.put("attribute:" + entry.getKey(), entry.getValue().getClass().getName());
                }
            }
            final var change = getterRequest(addedGetterBytes());
            final var policy = JacksonEnhancedRedefinitionPolicy.guard(context.getClassLoader(), () -> context, ignored -> true);
            final String inventory = String.join("\n", beans.entrySet().stream().map(Object::toString).toList());
            assertAll(() -> assertTrue(policy.allows(change), "stock servlet pre-check:\n" + inventory),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "stock servlet post-check:\n" + inventory));
        }
    }

    @Test
    void stockTomcatFactorySingletonRemainsEligible() throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("serverFactory",
                new org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory(0));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "stock Tomcat factory pre-check"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "stock Tomcat factory post-check"));
        }
    }

    @Test
    void tomcatFactorySubclassStillVetoes() throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("serverFactory",
                new org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory(0) { });
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @Test
    void customizedTomcatFactoryRetainingWriterStillVetoes() throws Exception {
        assertRetainedWriterOwnershipVetoes(2, false, writer -> {
            final var factory = new org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory(0);
            factory.addContextCustomizers(context -> {
                throw new AssertionError("customizer must not execute: " + writer.getClass());
            });
            return factory;
        });
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    @SuppressWarnings("removal")
    void springHandlerUsingInspectedParentFactoryRemainsEligible(final int version) throws Exception {
        try (var parent = new GenericApplicationContext(); var context = new GenericApplicationContext()) {
            parent.refresh();
            context.setParent(parent);
            final Object handler;
            if (version == 2) {
                handler = new org.springframework.http.converter.json.SpringHandlerInstantiator(parent.getBeanFactory());
            } else {
                final var constructor = Class.forName("org.springframework.boot.jackson.autoconfigure.SpringBeanHandlerInstantiator")
                    .getDeclaredConstructor(org.springframework.beans.factory.config.AutowireCapableBeanFactory.class);
                constructor.setAccessible(true);
                handler = constructor.newInstance(parent.getBeanFactory());
            }
            final Object mapper = mapper(version);
            configureHandlerInstantiator(mapper, version, "serialization", handler);
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void unmodifiableMapCannotHideRetainedWriter(final int version) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false,
            writer -> java.util.Collections.unmodifiableMap(java.util.Map.of("writer", writer)));
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void arbitraryBootInfrastructureRetainingWriterStillVetoes(final int version) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, writer -> {
            final var bootstrap = new org.springframework.boot.bootstrap.DefaultBootstrapContext();
            bootstrap.register(Object.class, context -> writer);
            return bootstrap;
        });
    }

    @Test
    void bootInfrastructureSubclassRetainingWriterVetoesWithoutCallbacks() throws Exception {
        assertRetainedWriterOwnershipVetoes(2, false, writer -> new org.springframework.boot.DefaultApplicationArguments() {
            private final Object retained = writer;
            @Override public String[] getSourceArgs() { throw new AssertionError("arguments getter: " + retained.getClass()); }
        });
    }

    @Test
    void stockBootContextWithoutMapperRemainsEligible() throws Exception {
        final var application = new org.springframework.boot.SpringApplication(EmptyConfiguration.class);
        application.setWebApplicationType(org.springframework.boot.WebApplicationType.NONE);
        application.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        application.setRegisterShutdownHook(false);
        try (var context = application.run()) {
            assertEmptyStockAutoConfigurationReport(context);
            final var change = getterRequest(addedGetterBytes());
            final var policy = JacksonEnhancedRedefinitionPolicy.guard(context.getClassLoader(), () -> context, ignored -> true);
            assertAll(() -> assertTrue(policy.allows(change), "stock Boot context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "stock Boot context post-check"));
        }
    }

    private static void assertEmptyStockAutoConfigurationReport(
        final org.springframework.context.ConfigurableApplicationContext context) throws Exception {
        final Object report = context.getBeanFactory().getSingleton("autoConfigurationReport");
        assertNotNull(report, "spring-boot-autoconfigure must register its standard report");
        assertEquals(org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport.class, report.getClass());
        assertTrue(((java.util.Map<?, ?>) cacheField(report, "outcomes")).isEmpty());
        assertTrue(((java.util.List<?>) cacheField(report, "exclusions")).isEmpty());
        assertTrue(((java.util.Set<?>) cacheField(report, "unconditionalClasses")).isEmpty());
        for (final String name : context.getBeanFactory().getSingletonNames()) {
            final Object bean = context.getBeanFactory().getSingleton(name);
            assertFalse(bean instanceof com.fasterxml.jackson.databind.ObjectMapper
                || bean instanceof tools.jackson.databind.ObjectMapper, "no mapper control: " + name);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"subclass", "delegate", "resourceLoader", "cache"})
    void autoConfigurationMetadataFactoryUnknownStateVetoes(final String kind) throws Exception {
        final var application = new org.springframework.boot.SpringApplication(EmptyConfiguration.class);
        application.setWebApplicationType(org.springframework.boot.WebApplicationType.NONE);
        application.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        application.setRegisterShutdownHook(false);
        try (var context = application.run()) {
            final Object wrapper = context.getBeanFactory().getSingleton(
                "org.springframework.boot.autoconfigure.internalCachingMetadataReaderFactory");
            assertNotNull(wrapper);
            final Object factory = cacheField(wrapper, "metadataReaderFactory");
            final var change = getterRequest(addedGetterBytes());
            final var policy = JacksonEnhancedRedefinitionPolicy.guard(context.getClassLoader(), () -> context, ignored -> true);
            assertAll(() -> assertTrue(policy.allows(change), "stock metadata wrapper pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "stock metadata wrapper post-check"));
            switch (kind) {
                case "subclass" -> setCacheField(wrapper, "metadataReaderFactory",
                    new org.springframework.core.type.classreading.CachingMetadataReaderFactory(context) {
                        @Override public org.springframework.core.type.classreading.MetadataReader getMetadataReader(
                            final org.springframework.core.io.Resource resource) {
                            throw new AssertionError("factory accessor");
                        }
                    });
                case "delegate" -> setCacheField(factory, "delegate",
                    new org.springframework.core.type.classreading.SimpleMetadataReaderFactory(context) {
                        @Override public org.springframework.core.io.ResourceLoader getResourceLoader() {
                            throw new AssertionError("delegate accessor");
                        }
                    });
                case "resourceLoader" -> setCacheField(factory, "resourceLoader",
                    new org.springframework.core.io.DefaultResourceLoader());
                case "cache" -> setCacheField(factory, "metadataReaderCache", new java.util.HashMap<>());
                default -> throw new IllegalArgumentException(kind);
            }
            assertAll(() -> assertFalse(policy.allows(change)), () -> assertFalse(policy.allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @CsvSource({"2,outcomes,writer", "3,outcomes,writer", "2,exclusions,writer",
        "3,exclusions,writer", "2,unconditionalClasses,writer", "3,unconditionalClasses,writer",
        "2,outcomes,serializer", "3,outcomes,serializer", "2,outcomes,codec", "3,outcomes,codec",
        "2,comparator,writer", "3,comparator,writer"})
    void autoConfigurationReportRetainingJacksonStateVetoes(final int version, final String slot,
        final String kind) throws Exception {
        assertRetainedWriterOwnershipVetoes(version, false, writer -> {
            try {
                final var constructor = org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport.class
                    .getDeclaredConstructor();
                constructor.setAccessible(true);
                final Object report = constructor.newInstance();
                final Object retained = switch (kind) {
                    case "writer" -> writer;
                    case "serializer" -> cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
                    case "codec" -> version == 2 ? new DirectRetainingFilter2(writer) : new DirectRetainingFilter3(writer);
                    default -> throw new IllegalArgumentException(kind);
                };
                switch (slot) {
                    case "outcomes" -> {
                        final var outcomes = new java.util.TreeMap<String, Object>();
                        outcomes.put("retained", retained);
                        setCacheField(report, slot, outcomes);
                    }
                    case "exclusions" -> setCacheField(report, slot, new java.util.ArrayList<>(List.of(retained)));
                    case "unconditionalClasses" -> setCacheField(report, slot, new java.util.HashSet<>(List.of(retained)));
                    case "comparator" -> setCacheField(report, "outcomes", new java.util.TreeMap<String, Object>((left, right) -> {
                        throw new AssertionError("report comparator must not execute: " + retained.getClass());
                    }));
                    default -> throw new IllegalArgumentException(slot);
                }
                return report;
            } catch (final Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    @Test
    void stockAnnotationContextWithoutMapperRemainsEligible() throws Exception {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext(EmptyConfiguration.class)) {
            assertEquals("org.springframework.context.annotation.ConfigurationClassParser$ImportStack",
                context.getBeanFactory().getSingleton(
                    "org.springframework.context.annotation.ConfigurationClassPostProcessor.importRegistry").getClass().getName());
            final var change = getterRequest(addedGetterBytes());
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "stock annotation context pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "stock annotation context post-check"));
        }
    }

    @Test
    void rebuiltContextClassLoaderDoesNotVetoStockMulticaster() throws Exception {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext(EmptyConfiguration.class)) {
            final ClassLoader reload = new java.net.URLClassLoader(new java.net.URL[0], context.getClassLoader());
            context.setClassLoader(reload);
            context.getBeanFactory().setBeanClassLoader(reload);
            final Object multicaster = context.getBean(org.springframework.context.event.ApplicationEventMulticaster.class);
            ((org.springframework.beans.factory.BeanClassLoaderAware) multicaster).setBeanClassLoader(reload);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "rebuilt loader pre-check"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "rebuilt loader post-check"));
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    public static class EmptyConfiguration { }

    @org.springframework.context.annotation.Configuration
    public static class OrdinaryConfiguration {
        private Object retained;
        @org.springframework.context.annotation.Bean
        public Other ordinaryBean() { return new Other(); }
    }

    @Test
    void stockTaskExecutionPropertiesRemainEligible() throws Exception {
        try (var context = new org.springframework.context.support.GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("task",
                new org.springframework.boot.autoconfigure.task.TaskExecutionProperties());
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "stock task properties pre-check"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "stock task properties post-check"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "org.springframework.boot.autoconfigure.task.TaskExecutionProperties",
        "grails.core.DefaultGrailsApplication"
    })
    void foreignLoaderDoesNotReceiveStockInfrastructureExemption(final String name) throws Exception {
        final var directory = java.nio.file.Files.createTempDirectory("foreign-stock");
        final ClassLoader foreign = foreignRetainingLoader(directory, name);
        try {
            final Class<?> type = foreign.loadClass(name);
            final Object spoof = type.getConstructor().newInstance();
            type.getField("retained").set(spoof,
                new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class));
            try (var context = new org.springframework.context.support.GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("spoof", spoof);
                context.refresh();
                final var change = getterRequest(addedGetterBytes());
                assertAll(() -> assertFalse(guard(context).allows(change), name),
                    () -> assertFalse(guard(context).allowsAfterRedefinition(change), name));
            }
        } finally {
            if (foreign instanceof java.io.Closeable closeable) { closeable.close(); }
            foreignClassFiles(directory);
        }
    }

    private static ClassLoader foreignRetainingLoader(final java.nio.file.Path directory, final String name) throws Exception {
        final int slash = name.lastIndexOf('.');
        final String pkg = name.substring(0, slash);
        final String simple = name.substring(slash + 1);
        final var sourceDir = directory.resolve(pkg.replace('.', java.io.File.separatorChar));
        java.nio.file.Files.createDirectories(sourceDir);
        java.nio.file.Files.writeString(sourceDir.resolve(simple + ".java"),
            "package " + pkg + "; public class " + simple + " { public Object retained; }");
        final var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (compiler == null) { throw new IllegalStateException("system compiler required"); }
        if (compiler.run(null, null, null, "-d", directory.toString(),
            sourceDir.resolve(simple + ".java").toString()) != 0) {
            throw new IllegalStateException("foreign class did not compile");
        }
        return new URLClassLoader(new java.net.URL[] {directory.toUri().toURL()}, null);
    }

    private static void foreignClassFiles(final java.nio.file.Path directory) throws java.io.IOException {
        try (var walk = java.nio.file.Files.walk(directory)) {
            final var paths = walk.sorted(java.util.Comparator.reverseOrder()).toList();
            for (final var path : paths) { java.nio.file.Files.deleteIfExists(path); }
        }
    }

    @Test
    void springEnhancedConfigurationRemainsEligibleWithoutOpaqueProxyExemption() throws Exception {
        try (var source = new org.springframework.context.annotation.AnnotationConfigApplicationContext(OrdinaryConfiguration.class);
            var context = new GenericApplicationContext()) {
            final Object configuration = source.getBeanFactory().getSingleton("jacksonEnhancedRedefinitionPolicyTest.OrdinaryConfiguration");
            assertNotNull(configuration);
            assertTrue(configuration.getClass().getName().contains("$$SpringCGLIB$$"));
            // Isolate the configuration from ImportStack so its failure is independent.
            context.getBeanFactory().registerSingleton("configuration", configuration);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final var policy = guard(context);
            assertAll(() -> assertTrue(policy.allows(change), "ordinary enhanced configuration pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "ordinary enhanced configuration post-check"));
        }
    }

    @Test
    void applicationNamedProxyStillVetoes() throws Exception {
        class Opaque$$ApplicationProxy { }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("proxy", new Opaque$$ApplicationProxy());
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @Test
    void enhancedConfigurationStillInspectsApplicationRetainedWriter() throws Exception {
        try (var source = new org.springframework.context.annotation.AnnotationConfigApplicationContext(OrdinaryConfiguration.class);
            var context = new GenericApplicationContext()) {
            final Object configuration = source.getBeanFactory().getSingleton("jacksonEnhancedRedefinitionPolicyTest.OrdinaryConfiguration");
            setCacheField(configuration, "retained", new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class));
            context.getBeanFactory().registerSingleton("configuration", configuration);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @Test
    void arbitrarySpringIterableDoesNotReceiveImportStackExemption() throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("list", new org.springframework.beans.factory.support.ManagedList<>());
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"attribute", "constructor"})
    void springMetadataSubclassesVetoWithoutInvokingGetters(final String kind) throws Exception {
        final Object metadata = kind.equals("attribute")
            ? new org.springframework.beans.BeanMetadataAttribute("value", "empty") {
                private static final long serialVersionUID = 1L;
                @Override public Object getValue() { throw new AssertionError("metadata getter"); }
            }
            : new org.springframework.beans.factory.config.ConstructorArgumentValues.ValueHolder("empty") {
                @Override public Object getValue() { throw new AssertionError("value-holder getter"); }
            };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("metadata", metadata);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertFalse(guard(context).allows(change)),
                () -> assertFalse(guard(context).allowsAfterRedefinition(change)));
        }
    }

    private void assertRetainedWriterOwnershipVetoes(final int version, final boolean converter,
        final java.util.function.Function<Object, Object> ownership) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must retain the old property table independently of mapper caches");
        final Object[] properties = (Object[]) cacheField(serializer, "_props");
        assertEquals(1, properties.length, "retained serializer has only the old value property");
        assertEquals("value", properties[0].getClass().getMethod("getName").invoke(properties[0]));
        assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()));
        final byte[] changed = addedGetterBytes();
        final Class<?> freshType = new ClassLoader(PrebuiltComponent.class.getClassLoader()) {
            Class<?> defineFreshType() { return defineClass(PrebuiltComponent.class.getName(), changed, 0, changed.length); }
        }.defineFreshType();
        assertTrue(json(mapper(version), freshType.getConstructor().newInstance()).contains("\"added\":null"),
            "fresh property table includes the proposed getter");
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        assertEmptyMapperCaches(mapper, version);
        final Object retained = ownership.apply(writer);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "cleared mapper pre-check control"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "cleared mapper post-check control"));
            context.getBeanFactory().registerSingleton("holder", converter ? new CodecHoldingConverter(retained) : retained);
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "retained ownership must veto stale prefetched writer: pre-check"),
                () -> assertFalse(after, "retained ownership must veto stale prefetched writer: post-check"),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")),
                () -> assertSame(properties, cacheField(serializer, "_props")),
                () -> assertEmptyMapperCaches(mapper, version));
        }
    }

    @ParameterizedTest @CsvSource({"2,false,writer", "2,true,writer", "3,false,writer", "3,true,writer",
        "2,false,filter", "2,true,filter", "3,false,filter", "3,true,filter",
        "2,false,nested", "2,true,nested", "3,false,nested", "3,true,nested",
        "2,false,nested-container", "2,true,nested-container", "3,false,nested-container", "3,true,nested-container"})
    void applicationHolderRetainingPrefetchedWriterVetoesAfterCacheEviction(final int version, final boolean converter,
        final String kind)
        throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object serializer = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(serializer, "fixture must retain the old property table independently of mapper caches");
        final Object[] properties = (Object[]) cacheField(serializer, "_props");
        assertEquals(1, properties.length, "retained serializer has only the old value property");
        assertEquals("value", properties[0].getClass().getMethod("getName").invoke(properties[0]));
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        final Object factory = cacheField(mapper, version == 2 ? "_jsonFactory" : "_streamFactory");
        final Object retained = switch (kind) {
            case "writer" -> writer;
            case "filter" -> version == 2 ? new DirectRetainingFilter2(writer) : new DirectRetainingFilter3(writer);
            case "nested" -> new State(null, writer);
            case "nested-container" -> Optional.of(List.of(new State(null, writer)));
            default -> throw new IllegalArgumentException(kind);
        };
        final var state = new State(cacheField(factory, "_recyclerPool"), retained);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "cleared mapper without retained-writer ownership"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "cleared mapper post-check control"));
            context.getBeanFactory().registerSingleton("holder", converter ? new CodecHoldingConverter(state) : state);
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "application holder retains a stale prefetched writer"),
                () -> assertFalse(after, "application holder post-check must veto the retained writer"),
                () -> assertSame(retained, state.retained),
                () -> assertSame(cacheField(factory, "_recyclerPool"), state.stockPool),
                () -> assertSame(serializer, cacheField(cacheField(writer, "_prefetch"), "valueSerializer")),
                () -> assertEmptyMapperCaches(mapper, version));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void defaultOrNullRecyclerPoolRemainsEligible(final int version, final boolean empty) throws Exception {
        final Object mapper = mapper(version);
        final Object factory = cacheField(mapper, version == 2 ? "_jsonFactory" : "_streamFactory");
        final Object pool = cacheField(factory, "_recyclerPool");
        assertEquals(version == 2 ? com.fasterxml.jackson.core.util.JsonRecyclerPools.ThreadLocalPool.class
            : tools.jackson.core.util.JsonRecyclerPools.ConcurrentDequePool.class, pool.getClass());
        if (empty) { setCacheField(factory, "_recyclerPool", null); }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change), "default/null pool pre-check"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change), "default/null pool post-check"),
                () -> assertSame(empty ? null : pool, cacheField(factory, "_recyclerPool")));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void emptyOptionalConverterRemainsEligible(final int version) throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper(version));
            context.getBeanFactory().registerSingleton("converter", new CodecHoldingConverter(Optional.empty()));
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void exactCodecInventoryMatchesSupportedDatabindJar(final int version) throws Exception {
        final Class<?> mapperType = version == 2 ? com.fasterxml.jackson.databind.ObjectMapper.class
            : tools.jackson.databind.ObjectMapper.class;
        final String prefix = mapperType.getPackageName().replace('.', '/') + "/";
        final var expected = new java.util.HashSet<String>();
        try (var jar = new java.util.jar.JarFile(Path.of(mapperType.getProtectionDomain().getCodeSource().getLocation().toURI()).toFile())) {
            for (final var entry : java.util.Collections.list(jar.entries())) {
                final String name = entry.getName();
                if ((name.startsWith(prefix + "ser/") || name.startsWith(prefix + "deser/"))
                    && name.endsWith(".class") && !name.endsWith("package-info.class")) {
                    expected.add(name.substring(prefix.length(), name.length() - ".class".length()).replace('/', '.'));
                }
            }
        }
        final var inventory = JacksonEnhancedRedefinitionPolicy.class.getDeclaredField("CODEC_TYPES_" + version);
        inventory.setAccessible(true);
        @SuppressWarnings("unchecked")
        final var actual = new java.util.HashSet<String>((java.util.Set<String>) inventory.get(null));
        // Jackson 3.1.5 ships NioPathHelper; Jackson 3.1.8+ replaced it with NioPathDeserializer
        // (whose default allowed-schemes collection is immutable and Path is already vetoed by the
        // raw Iterable guard); Jackson 3.2.4 adds ObjectArraySerializer$TypeIdCheck; Jackson 3.3.1
        // adds PatternDeserializer, ThrowableDeserializer$StdPropNames,
        // JsonValueSerializer$JsonValueProperty, and MapSerializer$ChainedMapProperty while removing
        // MethodProperty$SetterHolder and BeanPropertyWriter$GetterHolder.
        if (version == 3) {
            final java.util.Set<String> v315Only = java.util.Set.of(
                "deser.jdk.JDKFromStringDeserializer$NioPathHelper",
                "deser.jdk.JDKFromStringDeserializer$NioPathHelper$NioPathWindowsChecker");
            final java.util.Set<String> v318Plus = java.util.Set.of(
                "deser.jdk.JDKFromStringDeserializer$NioPathDeserializer",
                "deser.jdk.JDKFromStringDeserializer$NioPathDeserializer$NioPathWindowsChecker");
            final java.util.Set<String> v324Plus = java.util.Set.of(
                "ser.jdk.ObjectArraySerializer$TypeIdCheck");
            final java.util.Set<String> v331Removed = java.util.Set.of(
                "deser.impl.MethodProperty$SetterHolder",
                "ser.BeanPropertyWriter$GetterHolder");
            final java.util.Set<String> v331Plus = java.util.Set.of(
                "deser.jdk.PatternDeserializer",
                "deser.jdk.ThrowableDeserializer$StdPropNames",
                "ser.jackson.JsonValueSerializer$JsonValueProperty",
                "ser.jdk.MapSerializer$ChainedMapProperty");
            if (expected.containsAll(v318Plus)) {
                actual.removeAll(v315Only);
                if (!expected.containsAll(v324Plus)) {
                    actual.removeAll(v324Plus);
                }
                if (expected.containsAll(v331Plus)) {
                    actual.removeAll(v331Removed);
                } else {
                    actual.removeAll(v331Plus);
                }
            } else {
                if (!expected.containsAll(v315Only)) {
                    actual.removeAll(v315Only);
                }
                actual.removeAll(v318Plus);
                actual.removeAll(v324Plus);
                actual.removeAll(v331Plus);
            }
        }
        final String requiredJackson3 = System.getProperty("triumph.testJackson3Version");
        if (version == 3 && requiredJackson3 != null && !requiredJackson3.isBlank()) {
            assertEquals(requiredJackson3, tools.jackson.core.json.PackageVersion.VERSION.toString());
            assertEquals(requiredJackson3, tools.jackson.databind.cfg.PackageVersion.VERSION.toString());
        }
        assertEquals(expected, actual);
    }

    @Test
    void serializedJackson3MapperRemainsEligibleWithPooledBufferRecycler() throws Exception {
        final var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        assertEquals("\"ok\"", mapper.writeValueAsString("ok"));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(
                () -> assertTrue(guard(context).allows(change), "pre-check must allow stock serialized mapper"),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change),
                    "post-check must allow stock serialized mapper"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void jackson331RetainedWrapperClassesFailClosedOrInspectTargets() throws Exception {
        final ClassLoader loader = tools.jackson.databind.ObjectMapper.class.getClassLoader();
        final Class<?> jsonValuePropertyClass;
        try {
            jsonValuePropertyClass = Class.forName(
                "tools.jackson.databind.ser.jackson.JsonValueSerializer$JsonValueProperty", false, loader);
        } catch (final ClassNotFoundException olderJackson3) {
            if ("3.3.1".equals(System.getProperty("triumph.testJackson3Version"))) {
                throw olderJackson3;
            }
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Requires Jackson Databind 3.3.1+");
            return;
        }
        final var source = tools.jackson.databind.json.JsonMapper.builder().build();
        final var stringType = source.constructType(String.class);

        // 1a. Positive control: safe JsonValueProperty (standard AnnotatedMethod + standard BeanProperty$Std enclosing)
        // on a standard JsonValueSerializer fixture must remain eligible.
        final var propCtor = jsonValuePropertyClass.getDeclaredConstructor(
            tools.jackson.databind.BeanProperty.class,
            tools.jackson.databind.PropertyName.class,
            tools.jackson.databind.JavaType.class,
            tools.jackson.databind.PropertyName.class,
            tools.jackson.databind.introspect.AnnotatedMember.class,
            tools.jackson.databind.PropertyMetadata.class);
        propCtor.setAccessible(true);
        final var safeEnclosing = new tools.jackson.databind.BeanProperty.Std(
            tools.jackson.databind.PropertyName.construct("outer"),
            stringType,
            null,
            null,
            tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final var safeAnnotatedMethod = new tools.jackson.databind.introspect.AnnotatedMethod(
            new tools.jackson.databind.introspect.TypeResolutionContext.Empty(source.getTypeFactory()),
            String.class.getMethod("toString"),
            null,
            null);
        final var safeJsonValueProp = propCtor.newInstance(
            safeEnclosing,
            tools.jackson.databind.PropertyName.construct("v"),
            stringType,
            null,
            safeAnnotatedMethod,
            tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderWithSafeProp = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        assertEquals(tools.jackson.databind.ser.jackson.JsonValueSerializer.class, holderWithSafeProp.getClass());
        setField(holderWithSafeProp, "_property", safeJsonValueProp);
        final var mapperSafeProp = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderWithSafeProp))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperSafeProp);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertTrue(guard(context).allows(change), "Safe JsonValueProperty must remain eligible");
            assertTrue(guard(context).allowsAfterRedefinition(change),
                "Safe JsonValueProperty must remain eligible post-redefinition");
        }

        // 1b. JsonValueProperty carrying RetainingAccessor3 (inherited BeanProperty$Std._member) must veto.
        final var retainingProp = propCtor.newInstance(
            null,
            tools.jackson.databind.PropertyName.construct("v"),
            stringType,
            null,
            new RetainingAccessor3(),
            tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderWithRetainingProp = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        assertEquals(tools.jackson.databind.ser.jackson.JsonValueSerializer.class, holderWithRetainingProp.getClass());
        setField(holderWithRetainingProp, "_property", retainingProp);
        final var mapper1 = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderWithRetainingProp))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper1);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change), "JsonValueProperty with RetainingAccessor3 must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "JsonValueProperty with RetainingAccessor3 must veto post-redefinition");
        }

        // 2. JsonValueProperty carrying an opaque custom enclosing BeanProperty must veto.
        final tools.jackson.databind.BeanProperty customEnclosing = new tools.jackson.databind.BeanProperty.Bogus() {
            @Override public String getName() { return "custom"; }
        };
        final var opaqueEnclosingProp = propCtor.newInstance(
            customEnclosing,
            tools.jackson.databind.PropertyName.construct("v"),
            stringType,
            null,
            null,
            tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderWithOpaqueEnclosing = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        assertEquals(tools.jackson.databind.ser.jackson.JsonValueSerializer.class, holderWithOpaqueEnclosing.getClass());
        setField(holderWithOpaqueEnclosing, "_property", opaqueEnclosingProp);
        final var mapper2 = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderWithOpaqueEnclosing))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper2);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change), "JsonValueProperty with custom enclosing BeanProperty must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "JsonValueProperty with custom enclosing BeanProperty must veto post-redefinition");
        }

        // 2b. JsonValueProperty whose JavaType carries a valueHandler, typeHandler, or nested contentHandler,
        // or whose enclosing BeanProperty$Std carries a decorated JavaType, must veto.
        final Object retainedWriter = tools.jackson.databind.json.JsonMapper.builder().build()
            .writerFor(PrebuiltComponent.class);
        final var collectionType = source.getTypeFactory().constructCollectionType(java.util.List.class, String.class);
        for (final var decorated : java.util.List.<Object[]>of(
            new Object[] { "valueHandler", safeEnclosing, stringType.withValueHandler(retainedWriter) },
            new Object[] { "typeHandler", safeEnclosing, stringType.withTypeHandler(retainedWriter) },
            new Object[] { "contentValueHandler", safeEnclosing, collectionType.withContentValueHandler(retainedWriter) },
            new Object[] { "enclosingValueHandler",
                new tools.jackson.databind.BeanProperty.Std(
                    tools.jackson.databind.PropertyName.construct("outer"),
                    stringType.withValueHandler(retainedWriter),
                    null, null, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL),
                stringType })) {
            final String label = (String) decorated[0];
            final var propWithHandler = propCtor.newInstance(
                decorated[1],
                tools.jackson.databind.PropertyName.construct("v"),
                decorated[2],
                null,
                safeAnnotatedMethod,
                tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
            final Object holderWithDecoratedType = cacheField(
                cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                    "_prefetch"),
                "valueSerializer");
            setField(holderWithDecoratedType, "_property", propWithHandler);
            final var mapperDecorated = tools.jackson.databind.json.JsonMapper.builder()
                .addModule(new tools.jackson.databind.module.SimpleModule()
                    .addSerializer(AccessorCarrier.class,
                        (tools.jackson.databind.ValueSerializer<Object>) holderWithDecoratedType))
                .build();
            try (var context = new GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("mapper", mapperDecorated);
                context.refresh();
                final var change = getterRequest(addedGetterBytes());
                assertFalse(guard(context).allows(change),
                    "JsonValueProperty with JavaType " + label + " must veto");
                assertFalse(guard(context).allowsAfterRedefinition(change),
                    "JsonValueProperty with JavaType " + label + " must veto post-redefinition");
            }
        }

        // 2c. Enclosing BeanPropertyWriter carrying a decorated nonTrivialBaseType (withValueHandler) must veto,
        // and an AnnotatedMethod carrying a custom TypeResolutionContext retaining a writer must veto.
        final var beanSer = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(AccessorCarrier.class),
                "_prefetch"),
            "valueSerializer");
        final var bpw = ((tools.jackson.databind.ser.BeanPropertyWriter[]) cacheField(beanSer, "_props"))[0];
        bpw.setNonTrivialBaseType(stringType.withValueHandler(retainedWriter));
        final var propWithDecoratedBpw = propCtor.newInstance(
            bpw,
            tools.jackson.databind.PropertyName.construct("v"),
            stringType,
            null,
            safeAnnotatedMethod,
            tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderWithDecoratedBpw = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderWithDecoratedBpw, "_property", propWithDecoratedBpw);
        final var mapperDecoratedBpw = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderWithDecoratedBpw))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperDecoratedBpw);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "Enclosing BeanPropertyWriter with decorated nonTrivialBaseType must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "Enclosing BeanPropertyWriter with decorated nonTrivialBaseType must veto post-redefinition");
        }

        final tools.jackson.databind.introspect.TypeResolutionContext opaqueTypeContext =
            new tools.jackson.databind.introspect.TypeResolutionContext() {
                @SuppressWarnings("unused")
                private final Object hidden = retainedWriter;
                @Override public tools.jackson.databind.JavaType resolveType(final java.lang.reflect.Type t) {
                    throw new AssertionError("must not invoke custom TypeResolutionContext");
                }
            };
        final var memberWithOpaqueCtx = new tools.jackson.databind.introspect.AnnotatedMethod(
            opaqueTypeContext, String.class.getMethod("toString"), null, null);
        final var propWithOpaqueCtx = propCtor.newInstance(
            safeEnclosing,
            tools.jackson.databind.PropertyName.construct("v"),
            stringType,
            null,
            memberWithOpaqueCtx,
            tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderWithOpaqueCtx = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderWithOpaqueCtx, "_property", propWithOpaqueCtx);
        final var mapperOpaqueCtx = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderWithOpaqueCtx))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperOpaqueCtx);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "AnnotatedMethod with custom TypeResolutionContext must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "AnnotatedMethod with custom TypeResolutionContext must veto post-redefinition");
        }

        // 2d. AnnotatedClass._config carrying defaultAttributes with a retained writer must veto.
        final var attrMapper = tools.jackson.databind.json.JsonMapper.builder()
            .defaultAttributes(tools.jackson.databind.cfg.ContextAttributes.getEmpty()
                .withSharedAttribute("retained", retainedWriter))
            .build();
        final Object serFromAttrMapper = cacheField(
            cacheField(attrMapper.writerFor(MethodValueCarrier.class), "_prefetch"),
            "valueSerializer");
        final var cleanMapperWithAttrSer = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) serFromAttrMapper))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", cleanMapperWithAttrSer);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "JsonValueSerializer retaining AnnotatedClass._config with writer attribute must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "JsonValueSerializer retaining AnnotatedClass._config with writer attribute must veto post-redefinition");
        }

        // 2e. Enclosing BeanPropertyWriter with internalSetting, custom member TypeResolutionContext,
        // and custom Annotation proxy inside AnnotationMap must all veto.
        final var beanSerInternal = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(AccessorCarrier.class),
                "_prefetch"),
            "valueSerializer");
        final var bpwInternal = ((tools.jackson.databind.ser.BeanPropertyWriter[]) cacheField(beanSerInternal, "_props"))[0];
        bpwInternal.setInternalSetting("old", retainedWriter);
        final var propWithBpwInternal = propCtor.newInstance(
            bpwInternal, tools.jackson.databind.PropertyName.construct("v"), stringType, null,
            safeAnnotatedMethod, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderBpwInternal = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderBpwInternal, "_property", propWithBpwInternal);
        final var mapperBpwInternal = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderBpwInternal))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperBpwInternal);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change), "BeanPropertyWriter internalSetting must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "BeanPropertyWriter internalSetting must veto post-redefinition");
        }

        final var beanSerMemberCtx = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(AccessorCarrier.class),
                "_prefetch"),
            "valueSerializer");
        final var bpwMemberCtx = ((tools.jackson.databind.ser.BeanPropertyWriter[]) cacheField(beanSerMemberCtx, "_props"))[0];
        final var bpwFieldWithOpaqueCtx = new tools.jackson.databind.introspect.AnnotatedField(
            opaqueTypeContext, AccessorCarrier.class.getField("value"), null);
        setField(bpwMemberCtx, "_member", bpwFieldWithOpaqueCtx);
        final var propWithBpwMemberCtx = propCtor.newInstance(
            bpwMemberCtx, tools.jackson.databind.PropertyName.construct("v"), stringType, null,
            safeAnnotatedMethod, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderBpwMemberCtx = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderBpwMemberCtx, "_property", propWithBpwMemberCtx);
        final var mapperBpwMemberCtx = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderBpwMemberCtx))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperBpwMemberCtx);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "Enclosing BeanPropertyWriter with custom member TypeResolutionContext must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "Enclosing BeanPropertyWriter with custom member TypeResolutionContext must veto post-redefinition");
        }

        final java.lang.annotation.Annotation customProxyAnn = (java.lang.annotation.Annotation)
            java.lang.reflect.Proxy.newProxyInstance(
                JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader(),
                new Class<?>[] { com.fasterxml.jackson.annotation.JsonValue.class },
                new java.lang.reflect.InvocationHandler() {
                    @SuppressWarnings("unused")
                    private final Object hidden = retainedWriter;
                    @Override public Object invoke(final Object proxy, final java.lang.reflect.Method method,
                        final Object[] args) {
                        throw new AssertionError("must not invoke custom annotation proxy");
                    }
                });
        final var customAnnMap = new tools.jackson.databind.introspect.AnnotationMap(
            new java.util.HashMap<>(java.util.Map.of(com.fasterxml.jackson.annotation.JsonValue.class, customProxyAnn)));
        final var memberWithCustomAnn = new tools.jackson.databind.introspect.AnnotatedMethod(
            new tools.jackson.databind.introspect.TypeResolutionContext.Empty(source.getTypeFactory()),
            String.class.getMethod("toString"), customAnnMap, null);
        final var propWithCustomAnn = propCtor.newInstance(
            safeEnclosing, tools.jackson.databind.PropertyName.construct("v"), stringType, null,
            memberWithCustomAnn, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderCustomAnn = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderCustomAnn, "_property", propWithCustomAnn);
        final var mapperCustomAnn = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderCustomAnn))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperCustomAnn);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change), "AnnotationMap with custom annotation proxy must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "AnnotationMap with custom annotation proxy must veto post-redefinition");
        }

        // 2f. Direct and imported Jackson 3.3.1 configuration extensions (GeneratorInitializer, CacheProvider,
        // custom JsonNodeFactory on SerializationConfig._base) plus BeanPropertyWriter._contextAnnotations
        // and AnnotatedParameter._type withValueHandler must all veto in both policy phases.
        final Class<?> genInitClass = Class.forName("tools.jackson.databind.cfg.GeneratorInitializer", false, loader);
        final Object genInitProxy = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] { genInitClass },
            new java.lang.reflect.InvocationHandler() {
                @SuppressWarnings("unused")
                private final Object hidden = retainedWriter;
                @Override public Object invoke(final Object proxy, final java.lang.reflect.Method method,
                    final Object[] args) {
                    return null;
                }
            });
        final var genInitBuilder = tools.jackson.databind.json.JsonMapper.builder();
        genInitBuilder.getClass().getMethod("generatorInitializer", genInitClass).invoke(genInitBuilder, genInitProxy);
        final var mapperWithGenInit = genInitBuilder.build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperWithGenInit);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change), "Custom GeneratorInitializer must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "Custom GeneratorInitializer must veto post-redefinition");
        }

        final var mapperWithCustomCacheProvider = tools.jackson.databind.json.JsonMapper.builder()
            .cacheProvider(new tools.jackson.databind.cfg.DefaultCacheProvider(100, 100, 100) {
                private static final long serialVersionUID = 1L;
                @SuppressWarnings("unused")
                private final Object hidden = retainedWriter;
            })
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperWithCustomCacheProvider);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change), "Custom CacheProvider must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "Custom CacheProvider must veto post-redefinition");
        }

        final var customNodeFactoryMapper = tools.jackson.databind.json.JsonMapper.builder()
            .nodeFactory(new tools.jackson.databind.node.JsonNodeFactory() {
                private static final long serialVersionUID = 1L;
                @SuppressWarnings("unused")
                private final Object hidden = retainedWriter;
            })
            .build();
        final Object serFromCustomNodeFactory = cacheField(
            cacheField(customNodeFactoryMapper.writerFor(MethodValueCarrier.class), "_prefetch"),
            "valueSerializer");
        final var cleanMapperWithNodeFactorySer = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) serFromCustomNodeFactory))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", cleanMapperWithNodeFactorySer);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "Imported JsonValueSerializer retaining custom JsonNodeFactory must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "Imported JsonValueSerializer retaining custom JsonNodeFactory must veto post-redefinition");
        }

        final var beanSerCtxAnn = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(AccessorCarrier.class),
                "_prefetch"),
            "valueSerializer");
        final var bpwCtxAnn = ((tools.jackson.databind.ser.BeanPropertyWriter[]) cacheField(beanSerCtxAnn, "_props"))[0];
        setField(bpwCtxAnn, "_contextAnnotations", customAnnMap);
        final var propWithBpwCtxAnn = propCtor.newInstance(
            bpwCtxAnn, tools.jackson.databind.PropertyName.construct("v"), stringType, null,
            safeAnnotatedMethod, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderBpwCtxAnn = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderBpwCtxAnn, "_property", propWithBpwCtxAnn);
        final var mapperBpwCtxAnn = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderBpwCtxAnn))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperBpwCtxAnn);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "BeanPropertyWriter._contextAnnotations with custom proxy must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "BeanPropertyWriter._contextAnnotations with custom proxy must veto post-redefinition");
        }

        final var decoratedParam = new tools.jackson.databind.introspect.AnnotatedParameter(
            safeAnnotatedMethod,
            stringType.withValueHandler(retainedWriter),
            new tools.jackson.databind.introspect.TypeResolutionContext.Empty(source.getTypeFactory()),
            null,
            0);
        final var propWithDecoratedParam = propCtor.newInstance(
            safeEnclosing, tools.jackson.databind.PropertyName.construct("v"), stringType, null,
            decoratedParam, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderDecoratedParam = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderDecoratedParam, "_property", propWithDecoratedParam);
        final var mapperDecoratedParam = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderDecoratedParam))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperDecoratedParam);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "AnnotatedParameter._type with valueHandler must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "AnnotatedParameter._type with valueHandler must veto post-redefinition");
        }

        // 2g. Direct BeanProperty.Std stored in StdDynamicSerializer._property (via JsonValueSerializer.withResolved)
        // with RetainingAccessor3 or decorated AnnotatedParameter must veto in both policy phases,
        // and BeanPropertyWriter inheriting ConcreteBeanPropertyBase._metadata MergeInfo with RetainingAccessor3 must veto.
        final var directStdRetaining = new tools.jackson.databind.BeanProperty.Std(
            tools.jackson.databind.PropertyName.construct("direct"), stringType, null,
            new RetainingAccessor3(), tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final var directStdParam = new tools.jackson.databind.BeanProperty.Std(
            tools.jackson.databind.PropertyName.construct("directParam"), stringType, null,
            decoratedParam, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        for (final var directCase : java.util.List.<Object[]>of(
            new Object[] { "directStdRetaining", directStdRetaining },
            new Object[] { "directStdParam", directStdParam })) {
            final String label = (String) directCase[0];
            final var baseJvs = (tools.jackson.databind.ser.jackson.JsonValueSerializer) cacheField(
                cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                    "_prefetch"),
                "valueSerializer");
            final Object resolved = baseJvs.withResolved(
                (tools.jackson.databind.BeanProperty) directCase[1], null, null, false);
            final var mapperDirect = tools.jackson.databind.json.JsonMapper.builder()
                .addModule(new tools.jackson.databind.module.SimpleModule()
                    .addSerializer(AccessorCarrier.class,
                        (tools.jackson.databind.ValueSerializer<Object>) resolved))
                .build();
            try (var context = new GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("mapper", mapperDirect);
                context.refresh();
                final var change = getterRequest(addedGetterBytes());
                assertFalse(guard(context).allows(change), "Direct BeanProperty.Std (" + label + ") must veto");
                assertFalse(guard(context).allowsAfterRedefinition(change),
                    "Direct BeanProperty.Std (" + label + ") must veto post-redefinition");
            }
        }

        final var beanSerMeta = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(AccessorCarrier.class),
                "_prefetch"),
            "valueSerializer");
        final var bpwMeta = ((tools.jackson.databind.ser.BeanPropertyWriter[]) cacheField(beanSerMeta, "_props"))[0];
        final var retainingMetadata = tools.jackson.databind.PropertyMetadata.STD_OPTIONAL.withMergeInfo(
            tools.jackson.databind.PropertyMetadata.MergeInfo.createForDefaults(new RetainingAccessor3()));
        setField(bpwMeta, "_metadata", retainingMetadata);
        final var propWithBpwMeta = propCtor.newInstance(
            bpwMeta, tools.jackson.databind.PropertyName.construct("v"), stringType, null,
            safeAnnotatedMethod, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL);
        final Object holderBpwMeta = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        setField(holderBpwMeta, "_property", propWithBpwMeta);
        final var mapperBpwMeta = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderBpwMeta))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperBpwMeta);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "BeanPropertyWriter inherited ConcreteBeanPropertyBase._metadata MergeInfo must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "BeanPropertyWriter inherited ConcreteBeanPropertyBase._metadata MergeInfo must veto post-redefinition");
        }

        // 2h. Retained MapProperty (direct in _property or wrapped in JsonValueProperty._enclosing)
        // carrying opaque _key or _value must fail closed in both policy phases.
        for (final boolean wrapInJsonValueProp : new boolean[] { false, true }) {
            for (final boolean onKey : new boolean[] { true, false }) {
                final var mapProp = new tools.jackson.databind.ser.jdk.MapProperty(null, null);
                mapProp.reset(onKey ? retainedWriter : "k", onKey ? "v" : retainedWriter, null, null);
                final Object prop = wrapInJsonValueProp
                    ? propCtor.newInstance(mapProp, tools.jackson.databind.PropertyName.construct("v"), stringType,
                        null, safeAnnotatedMethod, tools.jackson.databind.PropertyMetadata.STD_OPTIONAL)
                    : mapProp;
                final Object holderMapProp = cacheField(
                    cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                        "_prefetch"),
                    "valueSerializer");
                setField(holderMapProp, "_property", prop);
                final var mapperMapProp = tools.jackson.databind.json.JsonMapper.builder()
                    .addModule(new tools.jackson.databind.module.SimpleModule()
                        .addSerializer(AccessorCarrier.class,
                            (tools.jackson.databind.ValueSerializer<Object>) holderMapProp))
                    .build();
                try (var context = new GenericApplicationContext()) {
                    context.getBeanFactory().registerSingleton("mapper", mapperMapProp);
                    context.refresh();
                    final var change = getterRequest(addedGetterBytes());
                    assertFalse(guard(context).allows(change),
                        "Retained MapProperty (wrapped=" + wrapInJsonValueProp + ", onKey=" + onKey + ") must veto");
                    assertFalse(guard(context).allowsAfterRedefinition(change),
                        "Retained MapProperty (wrapped=" + wrapInJsonValueProp + ", onKey=" + onKey + ") must veto post");
                }
            }
        }

        // 3a. Positive control: ThrowableDeserializer$StdPropNames with unrelated Single/Multi ViewMatchers must allow.
        final Class<?> stdPropNamesClass = Class.forName(
            "tools.jackson.databind.deser.jdk.ThrowableDeserializer$StdPropNames", false, loader);
        final var stdPropCtor = stdPropNamesClass.getDeclaredConstructor(
            String.class, String.class, String.class, String.class, String.class,
            tools.jackson.databind.util.ViewMatcher.class,
            tools.jackson.databind.util.ViewMatcher.class);
        stdPropCtor.setAccessible(true);
        final var throwableCtor = tools.jackson.databind.deser.jdk.ThrowableDeserializer.class.getDeclaredConstructor(
            tools.jackson.databind.deser.bean.BeanDeserializer.class, stdPropNamesClass);
        throwableCtor.setAccessible(true);
        final var baseBeanDeser = (tools.jackson.databind.deser.bean.BeanDeserializer) cacheField(
            tools.jackson.databind.json.JsonMapper.builder().build().readerFor(AccessorCarrier.class),
            "_rootDeserializer");
        final var safeStdPropNames = stdPropCtor.newInstance(
            "message", "localizedMessage", "suppressed", "cause", "stackTrace",
            tools.jackson.databind.util.ViewMatcher.construct(new Class<?>[] { String.class }),
            tools.jackson.databind.util.ViewMatcher.construct(new Class<?>[] { Integer.class, Long.class }));
        final Object safeThrowableDeser = throwableCtor.newInstance(baseBeanDeser, safeStdPropNames);
        assertEquals(tools.jackson.databind.deser.jdk.ThrowableDeserializer.class, safeThrowableDeser.getClass());
        final var mapperSafeThrowable = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addDeserializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueDeserializer<AccessorCarrier>) safeThrowableDeser))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapperSafeThrowable);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertTrue(guard(context).allows(change),
                "ThrowableDeserializer$StdPropNames with unrelated ViewMatchers must remain eligible");
            assertTrue(guard(context).allowsAfterRedefinition(change),
                "ThrowableDeserializer$StdPropNames with unrelated ViewMatchers must remain eligible post-redefinition");
        }

        // 3b. ThrowableDeserializer$StdPropNames referencing PrebuiltComponent in ViewMatcher$Single must veto.
        final var viewMatcher = tools.jackson.databind.util.ViewMatcher.construct(
            new Class<?>[] { PrebuiltComponent.class });
        final var stdPropNames = stdPropCtor.newInstance(
            "message", "localizedMessage", "suppressed", "cause", "stackTrace", viewMatcher, null);
        final Object throwableDeser = throwableCtor.newInstance(baseBeanDeser, stdPropNames);
        final var mapper3 = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addDeserializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueDeserializer<AccessorCarrier>) throwableDeser))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper3);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "ThrowableDeserializer$StdPropNames ViewMatcher referencing target class must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "ThrowableDeserializer$StdPropNames ViewMatcher referencing target class must veto post-redefinition");
        }

        // 3c. ThrowableDeserializer$StdPropNames with ViewMatcher$Multi targeting PrebuiltComponent must veto.
        final var multiStdPropNames = stdPropCtor.newInstance(
            "message", "localizedMessage", "suppressed", "cause", "stackTrace",
            null,
            tools.jackson.databind.util.ViewMatcher.construct(new Class<?>[] { String.class, PrebuiltComponent.class }));
        final Object multiThrowableDeser = throwableCtor.newInstance(baseBeanDeser, multiStdPropNames);
        final var mapper3Multi = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addDeserializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueDeserializer<AccessorCarrier>) multiThrowableDeser))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper3Multi);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "ThrowableDeserializer$StdPropNames Multi ViewMatcher referencing target class must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "ThrowableDeserializer$StdPropNames Multi ViewMatcher referencing target class must veto post-redefinition");
        }

        // 3d. ThrowableDeserializer$StdPropNames with custom ViewMatcher subclass must fail closed.
        final var customViewMatcher = new tools.jackson.databind.util.ViewMatcher() {
            private static final long serialVersionUID = 1L;
            @Override public boolean isVisibleForView(final Class<?> activeView) { return true; }
        };
        final var customStdPropNames = stdPropCtor.newInstance(
            "message", "localizedMessage", "suppressed", "cause", "stackTrace", customViewMatcher, null);
        final Object customThrowableDeser = throwableCtor.newInstance(baseBeanDeser, customStdPropNames);
        final var mapper3Custom = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addDeserializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueDeserializer<AccessorCarrier>) customThrowableDeser))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper3Custom);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change),
                "ThrowableDeserializer$StdPropNames custom ViewMatcher subclass must veto");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "ThrowableDeserializer$StdPropNames custom ViewMatcher subclass must veto post-redefinition");
        }

        // 4. Retained MapSerializer$ChainedMapProperty must fail closed.
        final Class<?> chainedClass = Class.forName(
            "tools.jackson.databind.ser.jdk.MapSerializer$ChainedMapProperty", false, loader);
        final var chainedCtor = chainedClass.getDeclaredConstructor(
            tools.jackson.databind.jsontype.TypeSerializer.class,
            tools.jackson.databind.BeanProperty.class,
            tools.jackson.databind.ser.jdk.MapProperty.class,
            tools.jackson.databind.ser.PropertyFilter.class,
            Object.class);
        chainedCtor.setAccessible(true);
        final var chained = chainedCtor.newInstance(null, null, null, null, new PrebuiltComponent());
        final Object holderWithChained = cacheField(
            cacheField(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(MethodValueCarrier.class),
                "_prefetch"),
            "valueSerializer");
        assertEquals(tools.jackson.databind.ser.jackson.JsonValueSerializer.class, holderWithChained.getClass());
        setField(holderWithChained, "_property", chained);
        final var mapper4 = tools.jackson.databind.json.JsonMapper.builder()
            .addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class,
                    (tools.jackson.databind.ValueSerializer<Object>) holderWithChained))
            .build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper4);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertFalse(guard(context).allows(change), "Retained ChainedMapProperty must fail closed");
            assertFalse(guard(context).allowsAfterRedefinition(change),
                "Retained ChainedMapProperty must fail closed post-redefinition");
        }
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                final var field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (final NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(target.getClass().getName() + "." + name);
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void stockFactoryWithNullOrOwningCodecRemainsEligible(final boolean mapping, final boolean empty) throws Exception {
        final com.fasterxml.jackson.core.JsonFactory factory = mapping ? new com.fasterxml.jackson.databind.MappingJsonFactory()
            : new com.fasterxml.jackson.core.JsonFactory();
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper(factory);
        factory.setCodec(empty ? null : mapper);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(guard(context).allows(change)),
                () -> assertTrue(guard(context).allowsAfterRedefinition(change)));
        }
    }

    static void atomicReferenceOwnershipProbe(final int version, final String kind, final boolean mutate) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object codec = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertNotNull(codec);
        final var reference = new AtomicReference<>(kind.equals("writer") ? writer : codec);
        final PassiveConverter converter = new ObjectHoldingConverter(reference);
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", converter);
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertEmptyMapperCaches(mapper, version);
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, converter.calls.get(), "inspection must not execute converter or its serializer");
            assertEmptyMapperCaches(mapper, version);
            assertSame(kind.equals("writer") ? writer : codec, reference.get());
            if (mutate) {
                final Object output = kind.equals("writer") ? reference.get() : mapperWithSerializer(version, reference.get());
                assertEquals("{\"value\":\"old\"}", json(output, new PrebuiltComponent()), "referent retains old property table");
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, "AtomicReference retains Jackson " + kind), () -> assertFalse(after));
        }
    }

    @SuppressWarnings("unchecked")
    private static Object mapperWithSerializer(final int version, final Object codec) {
        if (version == 2) {
            return com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(
                new com.fasterxml.jackson.databind.module.SimpleModule().addSerializer(PrebuiltComponent.class,
                    (com.fasterxml.jackson.databind.JsonSerializer<PrebuiltComponent>) codec)).build();
        }
        return tools.jackson.databind.json.JsonMapper.builder().addModule(
            new tools.jackson.databind.module.SimpleModule().addSerializer(PrebuiltComponent.class,
                (tools.jackson.databind.ValueSerializer<PrebuiltComponent>) codec)).build();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void atomicReferenceSubclassVetoesEvenWithEmptyReferent(final boolean nested) throws Exception {
        final var reference = new AtomicReference<Object>() {
            private static final long serialVersionUID = 1L;
            private final Object retained = new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class);
            @Override public String toString() { throw new AssertionError("reference callback"); }
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new ObjectHoldingConverter(nested ? List.of(reference) : reference));
            context.refresh();
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void exactAtomicReferenceWithoutJacksonStateRemainsEligible(final boolean empty) throws Exception {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new ObjectHoldingConverter(
                new AtomicReference<>(empty ? null : new com.fasterxml.jackson.databind.ObjectMapper())));
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void atomicReferenceOpaqueSerializerVetoesWithoutInvocation(final int version) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final Object codec = version == 2 ? new com.fasterxml.jackson.databind.JsonSerializer<Object>() {
            @Override public void serialize(final Object bean, final com.fasterxml.jackson.core.JsonGenerator generator,
                final com.fasterxml.jackson.databind.SerializerProvider provider) {
                calls.incrementAndGet();
                throw new AssertionError("serializer callback");
            }
        } : new tools.jackson.databind.ValueSerializer<Object>() {
            @Override public void serialize(final Object bean, final tools.jackson.core.JsonGenerator generator,
                final tools.jackson.databind.SerializationContext context) {
                calls.incrementAndGet();
                throw new AssertionError("serializer callback");
            }
        };
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new ObjectHoldingConverter(new AtomicReference<>(codec)));
            context.refresh();
            final boolean before = guard(context).allows(request(PrebuiltComponent.class));
            final boolean after = guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class));
            assertAll(() -> assertFalse(before), () -> assertFalse(after), () -> assertEquals(0, calls.get()));
        }
    }

    public static final class AccessorCarrier { public String value = "carrier"; }
    public static final class FieldValueCarrier {
        @com.fasterxml.jackson.annotation.JsonValue public String value = "field";
    }
    public static final class MethodValueCarrier {
        private static final AtomicInteger CALLS = new AtomicInteger();
        @com.fasterxml.jackson.annotation.JsonValue public String value() { CALLS.incrementAndGet(); return "method"; }
    }

    @ParameterizedTest @CsvSource({"2,field", "3,field", "2,method", "3,method"})
    void exactStandardJsonValueAccessorsRemainEligible(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final Object bean = kind.equals("field") ? new FieldValueCarrier() : new MethodValueCarrier();
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, bean.getClass());
        final Object codec = cacheField(cacheField(writer, "_prefetch"), "valueSerializer");
        assertEquals((version == 2 ? "com.fasterxml.jackson" : "tools.jackson") + ".databind.introspect.Annotated"
            + (kind.equals("field") ? "Field" : "Method"), cacheField(codec, "_accessor").getClass().getName());
        MethodValueCarrier.CALLS.set(0);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
            assertEquals(0, MethodValueCarrier.CALLS.get(), "inspection must not execute standard accessor");
            assertEquals("\"" + kind + "\"", json(mapper, bean));
        }
    }

    public static final class RetainingAccessor2 extends com.fasterxml.jackson.databind.introspect.VirtualAnnotatedMember {
        private static final long serialVersionUID = 1L;
        private final com.fasterxml.jackson.databind.ObjectWriter retained;
        private final AtomicInteger calls = new AtomicInteger();
        RetainingAccessor2() {
            super(null, AccessorCarrier.class, "virtual", com.fasterxml.jackson.databind.type.TypeFactory.defaultInstance()
                .constructType(String.class));
            final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            retained = mapper.writerFor(PrebuiltComponent.class);
            mapper.clearCaches();
        }
        @Override public Object getValue(final Object bean) {
            calls.incrementAndGet();
            try { return retained.writeValueAsString(new PrebuiltComponent()); }
            catch (final java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }
    }
    public static final class RetainingAccessor3 extends tools.jackson.databind.introspect.VirtualAnnotatedMember {
        private static final long serialVersionUID = 1L;
        private final transient tools.jackson.databind.ObjectWriter retained;
        private final AtomicInteger calls = new AtomicInteger();
        RetainingAccessor3() {
            super(null, AccessorCarrier.class, "virtual", tools.jackson.databind.type.TypeFactory.createDefaultInstance()
                .constructType(String.class));
            final var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
            retained = mapper.writerFor(PrebuiltComponent.class);
            mapper.clearCaches();
        }
        @Override public Object getValue(final Object bean) {
            calls.incrementAndGet();
            return retained.writeValueAsString(new PrebuiltComponent());
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void customJsonValueAccessorVetoesWithEmptyMapperCaches(final int version) throws Exception {
        customJsonValueAccessorProbe(version, false);
    }

    @SuppressWarnings("unchecked")
    static void customJsonValueAccessorProbe(final int version, final boolean mutate) throws Exception {
        final Object accessor = version == 2 ? new RetainingAccessor2() : new RetainingAccessor3();
        final Object mapper;
        final Object codec;
        final AtomicInteger calls;
        if (version == 2) {
            final var source = new com.fasterxml.jackson.databind.ObjectMapper();
            codec = com.fasterxml.jackson.databind.ser.std.JsonValueSerializer.construct(source.getSerializationConfig(),
                (RetainingAccessor2) accessor, null, null);
            mapper = source.registerModule(new com.fasterxml.jackson.databind.module.SimpleModule().addSerializer(
                AccessorCarrier.class, (com.fasterxml.jackson.databind.JsonSerializer<Object>) codec));
            calls = ((RetainingAccessor2) accessor).calls;
        } else {
            final var source = tools.jackson.databind.json.JsonMapper.builder().build();
            codec = tools.jackson.databind.ser.jackson.JsonValueSerializer.construct(source.serializationConfig(),
                source.constructType(AccessorCarrier.class), source.constructType(String.class), true, null, null,
                (RetainingAccessor3) accessor);
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(new tools.jackson.databind.module.SimpleModule()
                .addSerializer(AccessorCarrier.class, (tools.jackson.databind.ValueSerializer<Object>) codec)).build();
            calls = ((RetainingAccessor3) accessor).calls;
        }
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        assertSame(accessor, cacheField(codec, "_accessor"));
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertEmptyMapperCaches(mapper, version);
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, calls.get(), "inspection must not execute accessor or serializer");
            assertEmptyMapperCaches(mapper, version);
            if (mutate) {
                assertEquals("\"{\\\"value\\\":\\\"old\\\"}\"", json(mapper, new AccessorCarrier()));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, "custom JsonValue accessor retains independent writer"), () -> assertFalse(after));
        }
    }

    public interface ApplicationConverter { }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void unknownTargetLayoutVetoesWithoutTargetCallbacks(final int version) throws Exception {
        unknownTargetLayoutProbe(version, false);
    }

    static void unknownTargetLayoutProbe(final int version, final boolean mutate) throws Exception {
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final PassiveConverter converter = new ObjectHoldingConverter(writer);
        final var source = new org.springframework.aop.TargetSource() {
            private final AtomicReference<Object> target = new AtomicReference<>(converter);
            @Override public Class<?> getTargetClass() { throw new AssertionError("getTargetClass callback"); }
            @Override public boolean isStatic() { throw new AssertionError("isStatic callback"); }
            @Override public Object getTarget() { throw new AssertionError("getTarget callback"); }
            @Override public void releaseTarget(final Object value) { throw new AssertionError("releaseTarget callback"); }
        };
        final Object proxy = java.lang.reflect.Proxy.newProxyInstance(JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader(),
            new Class<?>[] {ApplicationConverter.class, org.springframework.aop.framework.Advised.class}, (object, method, args) -> {
                if (method.getName().equals("getTargetSource")) { return source; }
                throw new AssertionError("proxy callback: " + method);
            });
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            context.getBeanFactory().registerSingleton("proxy", proxy);
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEmptyMapperCaches(mapper, version);
            assertSame(converter, source.target.get());
            assertEquals(0, converter.calls.get());
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(writer, new PrebuiltComponent()));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, "unknown target field layout cannot establish unrelated target"),
                () -> assertFalse(after));
        }
    }

    @ParameterizedTest @CsvSource({"2,object,writer", "3,object,writer", "2,generic,writer", "3,generic,writer",
        "2,serializable,writer", "2,object,reader", "3,object,reader", "2,generic,reader", "3,generic,reader",
        "2,serializable,reader", "2,object,mapper", "3,object,mapper", "2,generic,mapper", "3,generic,mapper",
        "2,serializable,mapper"})
    void erasedConverterFieldsDiscoverRuntimeJacksonHolders(final int version, final String declaration,
        final String kind) throws Exception {
        erasedConverterProbe(version, declaration, kind, false);
    }

    static void erasedConverterProbe(final int version, final String declaration, final String kind,
        final boolean mutate) throws Exception {
        final Object mapper = mapper(version);
        final Object retained;
        if (kind.equals("mapper")) {
            json(mapper, new PrebuiltComponent());
            retained = mapper;
        } else {
            retained = mapper.getClass().getMethod(kind.equals("writer") ? "writerFor" : "readerFor", Class.class)
                .invoke(mapper, PrebuiltComponent.class);
            mapper.getClass().getMethod("clearCaches").invoke(mapper);
            assertEmptyMapperCaches(mapper, version);
            assertNotNull(kind.equals("writer") ? cacheField(cacheField(retained, "_prefetch"), "valueSerializer")
                : cacheField(retained, "_rootDeserializer"));
        }
        final PassiveConverter converter = switch (declaration) {
            case "object" -> new ObjectHoldingConverter(retained);
            case "serializable" -> new SerializableHoldingConverter((java.io.Serializable) retained);
            case "generic" -> new GenericHoldingConverter<>(retained);
            default -> throw new IllegalArgumentException(declaration);
        };
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", converter);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, converter.calls.get(), "inspection must not execute converter");
            if (!kind.equals("mapper")) { assertEmptyMapperCaches(mapper, version); }
            if (mutate && kind.equals("writer")) {
                assertFalse(json(retained, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, "erased field retains Jackson " + kind), () -> assertFalse(after));
        }
    }

    @ParameterizedTest @CsvSource({"2,hash", "3,hash", "2,linked", "3,linked", "2,list", "3,list"})
    void ownershipContainerSubclassesVetoWithoutTraversalCallbacks(final int version, final String kind) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final Object mapper = mapper(version);
        json(mapper, new Dto());
        final Object container;
        if (kind.equals("list")) {
            final var list = new java.util.ArrayList<Object>() {
                private static final long serialVersionUID = 1L;
                @Override public java.util.Iterator<Object> iterator() { calls.incrementAndGet(); return List.of().iterator(); }
                @Override public int size() { calls.incrementAndGet(); return 0; }
                @Override public boolean isEmpty() { calls.incrementAndGet(); return true; }
            };
            list.add(mapper);
            assertSame(mapper, list.get(0));
            container = list;
        } else {
            final java.util.Map<String, Object> map = kind.equals("hash") ? new java.util.HashMap<>() {
                private static final long serialVersionUID = 1L;
                @Override public java.util.Collection<Object> values() { calls.incrementAndGet(); return List.of(); }
                @Override public int size() { calls.incrementAndGet(); return 0; }
                @Override public boolean isEmpty() { calls.incrementAndGet(); return true; }
            } : new java.util.LinkedHashMap<>() {
                private static final long serialVersionUID = 1L;
                @Override public java.util.Collection<Object> values() { calls.incrementAndGet(); return List.of(); }
                @Override public int size() { calls.incrementAndGet(); return 0; }
                @Override public boolean isEmpty() { calls.incrementAndGet(); return true; }
            };
            map.put("mapper", mapper);
            assertSame(mapper, map.get("mapper"));
            assertSame(mapper, map.entrySet().iterator().next().getValue());
            container = map;
        }
        calls.set(0);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new ContainerHoldingConverter(container));
            context.refresh();
            final boolean before = guard(context).allows(request(Dto.class));
            final boolean after = guard(context).allowsAfterRedefinition(request(Dto.class));
            assertAll(() -> assertFalse(before, "unknown ownership container must veto"), () -> assertFalse(after),
                () -> assertEquals(0, calls.get(), "inspection must not execute container callbacks"));
            assertEquals("{\"value\":\"old\"}", json(mapper, new Dto()));
        }
    }

    public static final class RetainingRootNameLookup2 extends com.fasterxml.jackson.databind.util.RootNameLookup {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingRootNameLookup2(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public com.fasterxml.jackson.databind.PropertyName findRootName(
            final com.fasterxml.jackson.databind.JavaType type, final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config) {
            return new com.fasterxml.jackson.databind.PropertyName(state.includesAdded() ? "new" : "old");
        }
        @Override public com.fasterxml.jackson.databind.PropertyName findRootName(
            final Class<?> type, final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config) {
            return new com.fasterxml.jackson.databind.PropertyName(state.includesAdded() ? "new" : "old");
        }
    }

    public static final class RetainingRootNameLookup3 extends tools.jackson.databind.util.RootNameLookup {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingRootNameLookup3(final RetainedConfigurationWriter state) { this.state = state; }
        @Override public tools.jackson.databind.PropertyName findRootName(
            final tools.jackson.databind.DatabindContext context, final tools.jackson.databind.JavaType type) {
            return new tools.jackson.databind.PropertyName(state.includesAdded() ? "new" : "old");
        }
        @Override public tools.jackson.databind.PropertyName findRootName(
            final tools.jackson.databind.DatabindContext context, final Class<?> type) {
            return new tools.jackson.databind.PropertyName(state.includesAdded() ? "new" : "old");
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    void customRootNameLookupVetoesWithoutCallbacksInEitherConfig(final int version, final String config) throws Exception {
        final var state = new RetainedConfigurationWriter(version);
        final Object retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained, "fixture must retain a prefetched serializer");
        final Object lookup = version == 2 ? new RetainingRootNameLookup2(state) : new RetainingRootNameLookup3(state);
        final Object cache = cacheField(lookup, "_rootNames");
        assertEquals(0, cache.getClass().getMethod("size").invoke(cache), "inherited cache must be empty");
        final Object mapper = mapper(version);
        final Object configuration = cacheField(mapper, "_" + config + "Config");
        setCacheField(configuration, "_rootNames", lookup);
        assertEmptyMapperCaches(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            final boolean before = policy.allows(change);
            final boolean after = policy.allowsAfterRedefinition(change);
            assertAll(() -> assertFalse(before, "custom root-name lookup retains independent writer: pre-check"),
                () -> assertFalse(after, "custom root-name lookup retains independent writer: post-check"),
                () -> assertEquals(0, state.calls.get(), "inspection must not execute root-name lookup"),
                () -> assertEquals(0, cache.getClass().getMethod("size").invoke(cache)),
                () -> assertSame(lookup, cacheField(configuration, "_rootNames")),
                () -> assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer")));
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    void exactStandardRootNameLookupStaysEligibleInEitherConfig(final int version, final String config) throws Exception {
        final Object mapper = mapper(version);
        final Object lookup = version == 2 ? new com.fasterxml.jackson.databind.util.RootNameLookup()
            : new tools.jackson.databind.util.RootNameLookup();
        setCacheField(cacheField(mapper, "_" + config + "Config"), "_rootNames", lookup);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var change = getterRequest(addedGetterBytes());
            assertAll(() -> assertTrue(policy.allows(change), "stock root-name lookup pre-check"),
                () -> assertTrue(policy.allowsAfterRedefinition(change), "stock root-name lookup post-check"));
        }
    }

    public static final class RetainingRootName2 extends com.fasterxml.jackson.databind.PropertyName {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingRootName2(final RetainedConfigurationWriter state) { super("root"); this.state = state; }
        @Override public com.fasterxml.jackson.core.SerializableString simpleAsEncoded(
            final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config) {
            return new com.fasterxml.jackson.core.io.SerializedString(state.includesAdded() ? "new" : "old");
        }
    }
    public static final class RetainingRootName3 extends tools.jackson.databind.PropertyName {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingRootName3(final RetainedConfigurationWriter state) { super("root"); this.state = state; }
        @Override public tools.jackson.core.SerializableString simpleAsEncoded(
            final tools.jackson.databind.cfg.MapperConfig<?> config) {
            return new tools.jackson.core.io.SerializedString(state.includesAdded() ? "new" : "old");
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void cachedRootNameValidatesRetainedPropertyName(final int version, final boolean custom) throws Exception {
        final var state = new RetainedConfigurationWriter(version);
        final Object retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained);
        assertEquals("{\"value\":\"old\"}", json(state.writer, new PrebuiltComponent()));
        final Object name;
        final Object mapper;
        final Object cached;
        if (version == 2) {
            name = custom ? new RetainingRootName2(state) : new com.fasterxml.jackson.databind.PropertyName("root");
            final var jackson = new com.fasterxml.jackson.databind.ObjectMapper();
            jackson.setAnnotationIntrospector(new com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector() {
                private static final long serialVersionUID = 1L;
                @Override public com.fasterxml.jackson.databind.PropertyName findRootName(
                    final com.fasterxml.jackson.databind.introspect.AnnotatedClass type) {
                    return (com.fasterxml.jackson.databind.PropertyName) name;
                }
            });
            cached = jackson.getSerializationConfig().findRootName(Other.class);
            jackson.setAnnotationIntrospector(new com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector());
            mapper = jackson;
        } else {
            name = custom ? new RetainingRootName3(state) : new tools.jackson.databind.PropertyName("root");
            final var jackson = tools.jackson.databind.json.JsonMapper.builder().annotationIntrospector(
                new tools.jackson.databind.introspect.JacksonAnnotationIntrospector() {
                    private static final long serialVersionUID = 1L;
                    @Override public tools.jackson.databind.PropertyName findRootName(
                        final tools.jackson.databind.cfg.MapperConfig<?> config,
                        final tools.jackson.databind.introspect.AnnotatedClass type) {
                        return (tools.jackson.databind.PropertyName) name;
                    }
                }).build();
            cached = jackson.serializationConfig().findRootName(jackson._serializationContext(), Other.class);
            // Jackson 3 is immutable; replace only the obsolete introspector, preserving the populated lookup.
            for (final String slot : List.of("_serializationConfig", "_deserializationConfig")) {
                setCacheField(cacheField(cacheField(jackson, slot), "_base"), "_annotationIntrospector",
                    new tools.jackson.databind.introspect.JacksonAnnotationIntrospector());
            }
            ((AtomicReference<?>) cacheField(serializerCache(jackson), "_readOnlyMap")).set(null);
            mapper = jackson;
        }
        assertSame(name, cached, "custom introspection must seed the exact stock lookup cache");
        assertEmptyMapperCaches(mapper, version);
        final Object lookup = cacheField(cacheField(mapper, "_serializationConfig"), "_rootNames");
        assertEquals(1, cacheField(lookup, "_rootNames").getClass().getMethod("size")
            .invoke(cacheField(lookup, "_rootNames")));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var change = getterRequest(addedGetterBytes());
            final boolean before = guard(context).allows(change);
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertAll(() -> assertEquals(!custom, before, "cached root-name pre-check"),
                () -> assertEquals(!custom, after, "cached root-name post-check"),
                () -> assertEquals(0, state.calls.get(), "root-name callbacks must not execute"),
                () -> assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer")),
                () -> assertEmptyMapperCaches(mapper, version));
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    void opaqueRootNameVetoesWithoutCallbackInEitherConfig(final int version, final String config) throws Exception {
        rootNameProbe(version, config, false);
    }

    static void rootNameProbe(final int version, final String config, final boolean mutate) throws Exception {
        final var state = new RetainedConfigurationWriter(version);
        final Object mapper = mapper(version);
        final Object name = version == 2 ? new RetainingRootName2(state) : new RetainingRootName3(state);
        final String slot = "_" + config + "Config";
        final Object configuration = cacheField(mapper, slot);
        setCacheField(mapper, slot, configuration.getClass().getMethod("withRootName", name.getClass().getSuperclass())
            .invoke(configuration, name));
        assertSame(name, cacheField(cacheField(mapper, slot), "_rootName"));
        assertEmptyMapperCaches(mapper, version);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, state.calls.get(), "inspection must not execute root-name callback");
            assertEmptyMapperCaches(mapper, version);
            if (mutate) {
                assertFalse(json(state.writer, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
                assertEquals("{\"old\":\"value\"}", json(mapper, "value"));
                assertEquals(1, state.calls.get(), "serving uses retained root-name writer");
            }
            assertAll(() -> assertFalse(before, "opaque root name retains independent codecs"), () -> assertFalse(after));
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    void absentAndExactStandardRootNamesStayEligible(final int version, final String config) throws Exception {
        final Object mapper = mapper(version);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            final String slot = "_" + config + "Config";
            final Object configuration = cacheField(mapper, slot);
            final Object name = version == 2 ? new com.fasterxml.jackson.databind.PropertyName("root")
                : new tools.jackson.databind.PropertyName("root");
            setCacheField(mapper, slot, configuration.getClass().getMethod("withRootName", name.getClass())
                .invoke(configuration, name));
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    public static final class DelegatingConverter extends PassiveConverter {
        private final org.springframework.http.converter.HttpMessageConverter<?> delegate;
        DelegatingConverter(final org.springframework.http.converter.HttpMessageConverter<?> delegate) {
            this.delegate = delegate;
        }
    }

    @ParameterizedTest @ValueSource(strings = {"wrapper", "hash-2", "hash-3", "immutable-2", "immutable-3"})
    void staleSuccessOwnershipReferencesVeto(final String scenario) throws Exception {
        staleSuccessOwnershipProbe(scenario, false);
    }

    @SuppressWarnings("removal")
    static void staleSuccessOwnershipProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("3") ? 3 : 2;
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final PassiveConverter converter;
        final PassiveConverter delegate;
        if (scenario.equals("wrapper")) {
            delegate = new PassiveConverter();
            delegate.setObjectMapper((com.fasterxml.jackson.databind.ObjectMapper) mapper);
            converter = new DelegatingConverter(delegate);
        } else {
            delegate = null;
            mapper.getClass().getMethod("clearCaches").invoke(mapper);
            assertEmptyMapperCaches(mapper, version);
            final java.util.Map<Object, Boolean> retained = scenario.startsWith("hash")
                ? new java.util.HashMap<>() : java.util.Map.of(writer, Boolean.TRUE);
            if (scenario.startsWith("hash")) { retained.put(writer, Boolean.TRUE); }
            converter = new ContainerHoldingConverter(retained);
        }
        assertNotNull(cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", converter);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, converter.calls.get(), "inspection must not execute wrapper");
            if (delegate != null) { assertEquals(0, delegate.calls.get(), "inspection must not execute delegate"); }
            if (mutate) {
                // Read the retained mapper/writer directly, never execute either converter.
                assertFalse(json(scenario.equals("wrapper") ? mapper : writer, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, scenario + " retains an unregistered codec"), () -> assertFalse(after));
        }
    }

    public static final class DelegateListConverter extends PassiveConverter {
        private final List<org.springframework.http.converter.HttpMessageConverter<?>> delegates;
        DelegateListConverter(final PassiveConverter delegate) { delegates = List.of(delegate); }
    }

    public static final class WriterMapConverter extends PassiveConverter {
        private final java.util.Map<?, ?> writers;
        WriterMapConverter(final Object writer, final boolean key) {
            writers = key ? java.util.Map.of(writer, "retained") : java.util.Map.of("retained", writer);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"list-2", "list-3", "map-2", "map-3", "key-2", "key-3", "array-2", "array-3"})
    void ordinaryOwnershipContainersVeto(final String scenario) throws Exception {
        ordinaryOwnershipContainerProbe(scenario, false);
    }

    @SuppressWarnings("removal")
    static void ordinaryOwnershipContainerProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("3") ? 3 : 2;
        final Object mapper = mapper(version);
        final Object writer = mapper.getClass().getMethod("writerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final PassiveConverter delegate = new PassiveConverter();
        if (version == 2) { delegate.setObjectMapper((com.fasterxml.jackson.databind.ObjectMapper) mapper); }
        final PassiveConverter converter = scenario.startsWith("list")
            ? new DelegateListConverter(version == 2 ? delegate : new ObjectHoldingConverter(mapper))
            : scenario.startsWith("array") ? new ObjectHoldingConverter(new Object[] {new Object[] {writer}})
            : new WriterMapConverter(writer, scenario.startsWith("key"));
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", converter);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, converter.calls.get());
            assertEquals(0, delegate.calls.get());
            if (mutate) {
                assertFalse(json(scenario.startsWith("list") ? mapper : writer, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, "ordinary ownership container"), () -> assertFalse(after));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"map", "list", "custom-map", "custom-list"})
    void ordinaryUnknownOwnershipContainersVetoWithoutCallbacks(final String kind) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final Object container = kind.equals("custom-map") ? new java.util.AbstractMap<Object, Object>() {
            @Override public java.util.Set<Entry<Object, Object>> entrySet() {
                calls.incrementAndGet(); throw new AssertionError("entrySet");
            }
            @Override public java.util.Collection<Object> values() {
                calls.incrementAndGet(); throw new AssertionError("values");
            }
            @Override public int size() { calls.incrementAndGet(); throw new AssertionError("size"); }
            @Override public boolean isEmpty() { calls.incrementAndGet(); throw new AssertionError("isEmpty"); }
        } : kind.equals("custom-list") ? opaqueList(calls) : java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {kind.equals("map") ? java.util.Map.class : List.class}, (proxy, method, args) -> {
                calls.incrementAndGet();
                throw new AssertionError("container callback: " + method);
            });
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("converter", new ObjectHoldingConverter(container));
            context.refresh();
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
            assertEquals(0, calls.get());
        }
    }

    public static final class UnwrappedChild { }
    public static final class UnwrappedWriterWrapper {
        @com.fasterxml.jackson.annotation.JsonUnwrapped
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = UnwrappedWriterDeserializer2.class)
        @tools.jackson.databind.annotation.JsonDeserialize(using = UnwrappedWriterDeserializer3.class)
        public UnwrappedChild child;
    }
    private static final AtomicInteger UNWRAPPED_CALLS = new AtomicInteger();

    private static List<Object> opaqueList(final AtomicInteger calls) {
        return new java.util.AbstractList<>() {
            @Override public Object get(final int index) { calls.incrementAndGet(); throw new AssertionError("get"); }
            @Override public int size() { calls.incrementAndGet(); throw new AssertionError("size"); }
            @Override public boolean isEmpty() { calls.incrementAndGet(); throw new AssertionError("isEmpty"); }
            @Override public java.util.Iterator<Object> iterator() { calls.incrementAndGet(); throw new AssertionError("iterator"); }
        };
    }

    @ParameterizedTest @CsvSource({"2,_properties", "3,_properties", "2,_creatorProperties", "3,_creatorProperties"})
    void unwrappedUnknownListsVetoWithoutCallbacks(final int version, final String slot) throws Exception {
        final Object mapper = mapper(version);
        mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper, "{}", UnwrappedDecision.class);
        final Object root = ((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).values().iterator().next();
        final Object handler = cacheField(root, "_unwrappedPropertyHandler");
        final AtomicInteger calls = new AtomicInteger();
        setCacheField(handler, slot, opaqueList(calls));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
            assertEquals(0, calls.get());
        }
    }

    public static final class UnwrappedWriterDeserializer2 extends com.fasterxml.jackson.databind.JsonDeserializer<UnwrappedChild> {
        private final Object writer;
        public UnwrappedWriterDeserializer2() { writer = null; }
        private UnwrappedWriterDeserializer2(final Object writer) { this.writer = writer; }
        @Override public com.fasterxml.jackson.databind.JsonDeserializer<UnwrappedChild> unwrappingDeserializer(
            final com.fasterxml.jackson.databind.util.NameTransformer transformer) {
            UNWRAPPED_CALLS.incrementAndGet();
            return new UnwrappedWriterDeserializer2(new com.fasterxml.jackson.databind.ObjectMapper().writerFor(PrebuiltComponent.class));
        }
        @Override public UnwrappedChild deserialize(final com.fasterxml.jackson.core.JsonParser parser,
            final com.fasterxml.jackson.databind.DeserializationContext context) throws java.io.IOException {
            UNWRAPPED_CALLS.incrementAndGet();
            parser.skipChildren();
            return new UnwrappedChild();
        }
    }

    public static final class UnwrappedWriterDeserializer3 extends tools.jackson.databind.ValueDeserializer<UnwrappedChild> {
        private final Object writer;
        public UnwrappedWriterDeserializer3() { writer = null; }
        private UnwrappedWriterDeserializer3(final Object writer) { this.writer = writer; }
        @Override public tools.jackson.databind.ValueDeserializer<UnwrappedChild> unwrappingDeserializer(
            final tools.jackson.databind.DeserializationContext context, final tools.jackson.databind.util.NameTransformer transformer) {
            UNWRAPPED_CALLS.incrementAndGet();
            return new UnwrappedWriterDeserializer3(tools.jackson.databind.json.JsonMapper.builder().build().writerFor(PrebuiltComponent.class));
        }
        @Override public UnwrappedChild deserialize(final tools.jackson.core.JsonParser parser,
            final tools.jackson.databind.DeserializationContext context) {
            UNWRAPPED_CALLS.incrementAndGet();
            parser.skipChildren();
            return new UnwrappedChild();
        }
    }

    @ParameterizedTest @CsvSource({"2,_properties", "3,_properties", "2,_creatorProperties", "3,_creatorProperties"})
    void unwrappedHandlerListsVeto(final int version, final String slot) throws Exception {
        unwrappedHandlerListProbe(version, slot, false);
    }

    static void unwrappedHandlerListProbe(final int version, final String slot, final boolean mutate) throws Exception {
        final Object mapper = mapper(version);
        mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper, "{}", UnwrappedWriterWrapper.class);
        final Object root = ((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).values().iterator().next();
        final Object handler = cacheField(root, "_unwrappedPropertyHandler");
        assertEquals((version == 2 ? "com.fasterxml.jackson" : "tools.jackson")
            + ".databind.deser.impl.UnwrappedPropertyHandler", handler.getClass().getName());
        final List<?> properties = (List<?>) cacheField(handler, "_properties");
        assertEquals(1, properties.size());
        final Object property = properties.getFirst();
        final Object retained = cacheField(property, "_valueDeserializer");
        final Object writer = cacheField(retained, "writer");
        assertNotNull(cacheField(cacheField(writer, "_prefetch"), "valueSerializer"));
        if (slot.equals("_creatorProperties")) {
            setCacheField(handler, "_creatorProperties", new java.util.ArrayList<>(properties));
            setCacheField(handler, "_properties", new java.util.ArrayList<>());
        }
        UNWRAPPED_CALLS.set(0);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, UNWRAPPED_CALLS.get(), "inspection must not execute deserializers");
            assertSame(retained, cacheField(property, "_valueDeserializer"));
            if (mutate) {
                assertFalse(json(writer, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":null"));
            }
            assertAll(() -> assertFalse(before, slot + " retains independent writer"), () -> assertFalse(after));
        }
    }

    public static final class UnwrappedDecision {
        @com.fasterxml.jackson.annotation.JsonUnwrapped
        public VisibilityDecision decision = new VisibilityDecision();
    }

    private static Object retainingNameTransformer(final int version, final RetainedConfigurationWriter state) {
        if (version == 2) {
            return new com.fasterxml.jackson.databind.util.NameTransformer() {
                @Override public String transform(final String name) { return (state.includesAdded() ? "new_" : "old_") + name; }
                @Override public String reverse(final String name) { throw new AssertionError("transformer reverse"); }
            };
        }
        return new tools.jackson.databind.util.NameTransformer() {
            @Override public String transform(final String name) { return (state.includesAdded() ? "new_" : "old_") + name; }
            @Override public String reverse(final String name) { throw new AssertionError("transformer reverse"); }
        };
    }

    private static Object standardNameTransformer(final int version, final String kind) {
        if (version == 2) {
            return switch (kind) {
                case "nop" -> com.fasterxml.jackson.databind.util.NameTransformer.NOP;
                case "prefix" -> com.fasterxml.jackson.databind.util.NameTransformer.simpleTransformer("pre_", null);
                case "suffix" -> com.fasterxml.jackson.databind.util.NameTransformer.simpleTransformer(null, "_post");
                default -> com.fasterxml.jackson.databind.util.NameTransformer.simpleTransformer("pre_", "_post");
            };
        }
        return switch (kind) {
            case "nop" -> tools.jackson.databind.util.NameTransformer.NOP;
            case "prefix" -> tools.jackson.databind.util.NameTransformer.simpleTransformer("pre_", null);
            case "suffix" -> tools.jackson.databind.util.NameTransformer.simpleTransformer(null, "_post");
            default -> tools.jackson.databind.util.NameTransformer.simpleTransformer("pre_", "_post");
        };
    }

    private static Object chainedNameTransformer(final int version, final Object nested) {
        return version == 2 ? com.fasterxml.jackson.databind.util.NameTransformer.chainedTransformer(
            (com.fasterxml.jackson.databind.util.NameTransformer) standardNameTransformer(version, "prefix"),
            (com.fasterxml.jackson.databind.util.NameTransformer) nested)
            : tools.jackson.databind.util.NameTransformer.chainedTransformer(
                (tools.jackson.databind.util.NameTransformer) standardNameTransformer(version, "prefix"),
                (tools.jackson.databind.util.NameTransformer) nested);
    }

    private static Object unwrappingMapper(final int version, final Object transformer) throws Exception {
        if (version == 2) {
            final var source = new com.fasterxml.jackson.databind.ObjectMapper();
            final var serializer = source.getSerializerProviderInstance().findValueSerializer(VisibilityDecision.class)
                .unwrappingSerializer((com.fasterxml.jackson.databind.util.NameTransformer) transformer);
            return new com.fasterxml.jackson.databind.ObjectMapper().registerModule(
                new com.fasterxml.jackson.databind.module.SimpleModule().addSerializer(VisibilityDecision.class, serializer));
        }
        final var source = tools.jackson.databind.json.JsonMapper.builder().build();
        final var serializer = source._serializationContext().findValueSerializer(VisibilityDecision.class)
            .unwrappingSerializer((tools.jackson.databind.util.NameTransformer) transformer);
        return tools.jackson.databind.json.JsonMapper.builder().addModule(
            new tools.jackson.databind.module.SimpleModule().addSerializer(VisibilityDecision.class, serializer)).build();
    }

    @ParameterizedTest @CsvSource({"2,direct", "3,direct", "2,chain", "3,chain", "2,property", "3,property"})
    void staleSuccessNameTransformerVeto(final int version, final String location) throws Exception {
        staleSuccessNameTransformerProbe(version, location, false);
    }

    static void staleSuccessNameTransformerProbe(final int version, final String location, final boolean mutate) throws Exception {
        final var state = new RetainedConfigurationWriter(version);
        final Object custom = retainingNameTransformer(version, state);
        final Object transformer = location.equals("chain") ? chainedNameTransformer(version, custom) : custom;
        final Object mapper = unwrappingMapper(version, location.equals("property")
            ? standardNameTransformer(version, "prefix") : transformer);
        final String original = json(mapper, new UnwrappedDecision());
        if (location.equals("property")) {
            final Object root = version == 2
                ? ((com.fasterxml.jackson.databind.ObjectMapper) mapper).getSerializerProviderInstance().findValueSerializer(UnwrappedDecision.class)
                : ((tools.jackson.databind.ObjectMapper) mapper)._serializationContext().findValueSerializer(UnwrappedDecision.class);
            final Object property = ((Object[]) cacheField(root, "_props"))[0];
            assertEquals(version == 2 ? "com.fasterxml.jackson.databind.ser.impl.UnwrappingBeanPropertyWriter"
                : "tools.jackson.databind.ser.bean.UnwrappingBeanPropertyWriter", property.getClass().getName());
            setCacheField(property, "_nameTransformer", transformer);
        }
        state.calls.set(0);
        final byte[] changed = addedGetterBytes();
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEquals(0, state.calls.get(), "inspection must not execute transformer");
            if (mutate && !location.equals("property")) {
                assertEquals(original, json(mapper, new UnwrappedDecision()), "cached transformed names stay old");
                final var freshState = new RetainedConfigurationWriter(version);
                final Object freshCustom = retainingNameTransformer(version, freshState);
                final Object fresh = unwrappingMapper(version, location.equals("chain")
                    ? chainedNameTransformer(version, freshCustom) : freshCustom);
                assertNotEquals(original, json(fresh, new UnwrappedDecision()), "fresh writer produces new transformed names");
            }
            assertAll(() -> assertFalse(before, location + " transformer retains independent writer"), () -> assertFalse(after));
        }
    }

    @ParameterizedTest @CsvSource({"2,nop", "3,nop", "2,prefix", "3,prefix", "2,suffix", "3,suffix",
        "2,both", "3,both", "2,chain", "3,chain"})
    void standardNameTransformersStayEligible(final int version, final String kind) throws Exception {
        final Object standard = standardNameTransformer(version, kind);
        final Object mapper = unwrappingMapper(version, kind.equals("chain") ? chainedNameTransformer(version, standard) : standard);
        json(mapper, new UnwrappedDecision());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void staleSuccessTypeFactoryCacheVeto(final int version) throws Exception {
        staleSuccessTypeFactoryProbe(version, false);
    }

    static void staleSuccessTypeFactoryProbe(final int version, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object reader = source.getClass().getMethod("readerFor", Class.class).invoke(source, PrebuiltComponent.class);
        final Object deserializer = cacheField(reader, "_rootDeserializer");
        assertNotNull(deserializer);
        final Object mapper;
        final Object cache;
        final Object cachedType;
        if (version == 2) {
            final var factory = com.fasterxml.jackson.databind.type.TypeFactory.createDefaultInstance();
            final var types = new com.fasterxml.jackson.databind.util.LRUMap<Object, com.fasterxml.jackson.databind.JavaType>(16, 100);
            final var type = factory.constructCollectionType(java.util.ArrayList.class, PrebuiltComponent.class)
                .withContentValueHandler(deserializer);
            types.put(List.class, type);
            mapper = new com.fasterxml.jackson.databind.ObjectMapper().setTypeFactory(factory.withCache(
                (com.fasterxml.jackson.databind.util.LookupCache<Object, com.fasterxml.jackson.databind.JavaType>) types));
            cache = types;
            cachedType = type;
        } else {
            final var factory = tools.jackson.databind.type.TypeFactory.createDefaultInstance();
            final var types = new tools.jackson.databind.util.SimpleLookupCache<Object, tools.jackson.databind.JavaType>(16, 100);
            final var type = factory.constructCollectionType(java.util.ArrayList.class, PrebuiltComponent.class)
                .withContentValueHandler(deserializer);
            types.put(List.class, type);
            mapper = tools.jackson.databind.json.JsonMapper.builder().typeFactory(factory.withCache(types))
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
            cache = cacheField(((tools.jackson.databind.ObjectMapper) mapper).getTypeFactory(), "_typeCache");
            assertNotSame(types, cache, "Jackson 3 snapshots the supplied type cache during build");
            @SuppressWarnings("unchecked")
            final var live = (tools.jackson.databind.util.SimpleLookupCache<Object, tools.jackson.databind.JavaType>) cache;
            live.put(List.class, type);
            cachedType = type;
        }
        assertEmptyMapperCaches(mapper, version);
        final byte[] changed;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/" + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var input = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(input, 0);
            input.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changed = output.toByteArray();
        }
        final var change = getterRequest(changed);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final boolean before = guard(context).allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changed));
            }
            final boolean after = guard(context).allowsAfterRedefinition(change);
            assertEmptyMapperCaches(mapper, version);
            assertSame(cachedType, cache.getClass().getMethod("get", Object.class).invoke(cache, List.class));
            if (mutate) {
                final String input = "[{\"value\":\"read\",\"added\":\"new\"}]";
                final var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> mapper.getClass().getMethod("readValue", String.class, Class.class).invoke(mapper, input, List.class));
                assertTrue(failure.getCause().getClass().getSimpleName().equals("UnrecognizedPropertyException"),
                    failure.getCause().toString());
                final Object fresh = mapper(version);
                final Object type = fresh.getClass().getMethod("getTypeFactory").invoke(fresh);
                final Object collection = type.getClass().getMethod("constructCollectionType", Class.class, Class.class)
                    .invoke(type, java.util.ArrayList.class, PrebuiltComponent.class);
                final Object freshReader = fresh.getClass().getMethod("readerFor", Class.forName(version == 2
                    ? "com.fasterxml.jackson.databind.JavaType" : "tools.jackson.databind.JavaType"))
                    .invoke(fresh, collection);
                final List<?> values = (List<?>) freshReader.getClass().getMethod("readValue", String.class).invoke(freshReader, input);
                assertEquals("new", PrebuiltComponent.class.getField("added").get(values.getFirst()));
            }
            assertAll(() -> assertFalse(before, "type cache retains content deserializer"), () -> assertFalse(after));
        }
    }

    private static void assertEmptyMapperCaches(final Object mapper, final int version) throws Exception {
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        assertNull(((AtomicReference<?>) cacheField(serializerCache(mapper), "_readOnlyMap")).get());
        assertTrue(((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).isEmpty());
        final Object contexts = cacheField(mapper, version == 2 ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        assertEquals(0, cache.getClass().getMethod("size").invoke(cache));
    }

    private static byte[] addedGetterBytes() throws Exception {
        return addedGetterBytes(null);
    }

    private static byte[] addedGetterBytes(final String value) throws Exception {
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var getter = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded", "()Ljava/lang/String;", null, null);
                    getter.visitCode();
                    if (value == null) { getter.visitInsn(org.objectweb.asm.Opcodes.ACONST_NULL); }
                    else { getter.visitLdcInsn(value); }
                    getter.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    getter.visitMaxs(1, 1);
                    getter.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            return output.toByteArray();
        }
    }

    private static EnhancedRedefinitionRequest getterRequest(final byte[] changed) throws Exception {
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changed);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
    }

    private static final class RetainingIgnorals extends com.fasterxml.jackson.annotation.JsonIgnoreProperties.Value {
        private static final long serialVersionUID = 1L;
        private final transient RetainedConfigurationWriter state;
        RetainingIgnorals(final RetainedConfigurationWriter state) {
            super(java.util.Set.of(), false, false, false, false);
            this.state = state;
        }
        @Override public java.util.Set<String> findIgnoredForSerialization() {
            return state.includesAdded() ? java.util.Set.of() : java.util.Set.of("selected");
        }
    }

    private static Object ignoralsMapper(final int version,
        final com.fasterxml.jackson.annotation.JsonIgnoreProperties.Value ignorals) {
        if (version == 2) {
            final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.configOverride(VisibilityDecision.class).setIgnorals(ignorals);
            return mapper;
        }
        return tools.jackson.databind.json.JsonMapper.builder()
            .withConfigOverride(VisibilityDecision.class, override -> override.setIgnorals(ignorals)).build();
    }

    private static Object separatorMapper(final int version, final RetainedConfigurationWriter state) throws Exception {
        final Class<?> contract = Class.forName((version == 2 ? "com.fasterxml.jackson" : "tools.jackson")
            + ".core.SerializableString");
        final Object separator = java.lang.reflect.Proxy.newProxyInstance(contract.getClassLoader(),
            new Class<?>[] {contract}, (proxy, method, arguments) -> {
                state.calls.incrementAndGet();
                final String text = json(state.writer, new PrebuiltComponent());
                final Object standard = version == 2 ? new com.fasterxml.jackson.core.io.SerializedString(text)
                    : new tools.jackson.core.io.SerializedString(text);
                return method.invoke(standard, arguments);
            });
        if (version == 2) {
            return new com.fasterxml.jackson.databind.ObjectMapper(new com.fasterxml.jackson.core.JsonFactoryBuilder()
                .rootValueSeparator((com.fasterxml.jackson.core.SerializableString) separator).build());
        }
        return tools.jackson.databind.json.JsonMapper.builder(tools.jackson.core.json.JsonFactory.builder()
            .rootValueSeparator((tools.jackson.core.SerializableString) separator).build()).build();
    }

    private static String sequence(final Object mapper) throws Exception {
        final var output = new java.io.StringWriter();
        if (mapper instanceof com.fasterxml.jackson.databind.ObjectMapper jackson2) {
            try (var values = jackson2.writer().writeValues(output)) { values.write("a"); values.write("b"); }
        } else {
            try (var values = ((tools.jackson.databind.ObjectMapper) mapper).writer().writeValues(output)) {
                values.write("a"); values.write("b");
            }
        }
        return output.toString();
    }

    @ParameterizedTest @ValueSource(strings = {"ignorals-2", "ignorals-3", "separator-2", "separator-3"})
    void retainedIgnoralsAndRootSeparatorVetoWithoutCallbacks(final String scenario) throws Exception {
        retainedIgnoralsAndRootSeparatorProbe(scenario, false);
    }

    static void retainedIgnoralsAndRootSeparatorProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final boolean ignorals = scenario.startsWith("ignorals");
        final var state = new RetainedConfigurationWriter(version);
        final Object mapper = ignorals ? ignoralsMapper(version, new RetainingIgnorals(state)) : separatorMapper(version, state);
        final Object retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained);
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        final var original = request(PrebuiltComponent.class);
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "I", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            state.calls.set(0);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, state.calls.get(), "inspection must not execute ignorals or separators");
            assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertFalse(json(state.writer, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":0"));
                final var freshState = new RetainedConfigurationWriter(version);
                final Object fresh = ignorals ? ignoralsMapper(version, new RetainingIgnorals(freshState))
                    : separatorMapper(version, freshState);
                final String stale = ignorals ? json(mapper, new VisibilityDecision()) : sequence(mapper);
                final String rebuilt = ignorals ? json(fresh, new VisibilityDecision()) : sequence(fresh);
                assertFalse(stale.contains(ignorals ? "\"selected\"" : "\"added\""), stale);
                assertTrue(rebuilt.contains(ignorals ? "\"selected\":2" : "\"added\":0"), rebuilt);
                assertTrue(state.calls.get() > 0, "serving must consult the retained writer");
            }
            assertAll(() -> assertFalse(before, scenario + " retains a writer outside mapper caches"),
                () -> assertFalse(after, scenario + " post-check must veto"));
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    void standardIgnoralsWithOpaqueSetVetoInEitherConfigWithoutCallbacks(final int version, final String config) throws Exception {
        final var calls = new AtomicInteger();
        final var ignored = new java.util.AbstractSet<String>() {
            @Override public int size() { calls.incrementAndGet(); throw new AssertionError("ignored size"); }
            @Override public java.util.Iterator<String> iterator() {
                calls.incrementAndGet(); throw new AssertionError("ignored iterator");
            }
        };
        final var value = com.fasterxml.jackson.annotation.JsonIgnoreProperties.Value.construct(ignored, false, false, false, false);
        assertEquals(com.fasterxml.jackson.annotation.JsonIgnoreProperties.Value.class, value.getClass());
        assertSame(ignored, cacheField(value, "_ignored"), "standard Value retains the supplied set");
        final Object configured = ignoralsMapper(version, value);
        final Object mapper = mapper(version);
        setCacheField(cacheField(mapper, "_" + config + "Config"), "_configOverrides",
            cacheField(cacheField(configured, "_" + config + "Config"), "_configOverrides"));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
            assertEquals(0, calls.get());
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void nullAndExactStandardRootSeparatorsStayEligible(final int version, final boolean absent) throws Exception {
        final Object mapper = version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper(
            new com.fasterxml.jackson.core.JsonFactoryBuilder().rootValueSeparator(absent ? null
                : new com.fasterxml.jackson.core.io.SerializedString("|")).build())
            : tools.jackson.databind.json.JsonMapper.builder(tools.jackson.core.json.JsonFactory.builder()
                .rootValueSeparator(absent ? null : new tools.jackson.core.io.SerializedString("|")).build()).build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,lookup", "3,lookup", "2,map", "3,map"})
    void unknownCacheTraversalVetoesWithoutCreatingLazyBean(final int version, final String kind) throws Exception {
        final var calls = new AtomicInteger();
        final var creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.registerBean("lazy", Other.class, () -> { creations.incrementAndGet(); return new Other(); },
                definition -> definition.setLazyInit(true));
            final Runnable callback = () -> { calls.incrementAndGet(); context.getBean("lazy"); };
            final Object mapper;
            if (kind.equals("map")) {
                mapper = mapper(version);
                setCacheField(mapper, "_rootDeserializers", new java.util.concurrent.ConcurrentHashMap<Object, Object>() {
                    private static final long serialVersionUID = 1L;
                    @Override public void forEach(final java.util.function.BiConsumer<? super Object, ? super Object> action) {
                        callback.run(); super.forEach(action);
                    }
                });
            } else if (version == 2) {
                mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().cacheProvider(
                    new com.fasterxml.jackson.databind.cfg.DefaultCacheProvider(100, 100, 100) {
                        private static final long serialVersionUID = 1L;
                        @Override protected <K, V> com.fasterxml.jackson.databind.util.LookupCache<K, V> _buildCache(final int maximum) {
                            return new com.fasterxml.jackson.databind.util.LRUMap<K, V>(4, maximum) {
                                private static final long serialVersionUID = 1L;
                                @Override public void contents(final java.util.function.BiConsumer<K, V> action) {
                                    callback.run(); super.contents(action);
                                }
                            };
                        }
                    }).build();
            } else {
                mapper = tools.jackson.databind.json.JsonMapper.builder().cacheProvider(
                    new tools.jackson.databind.cfg.DefaultCacheProvider(100, 100, 100) {
                        private static final long serialVersionUID = 1L;
                        @Override protected <K, V> tools.jackson.databind.util.LookupCache<K, V> _buildCache(final int maximum) {
                            return new tools.jackson.databind.util.SimpleLookupCache<K, V>(4, maximum) {
                                private static final long serialVersionUID = 1L;
                                @Override public tools.jackson.databind.util.SimpleLookupCache<K, V> snapshot() { return this; }
                                @Override public void contents(final java.util.function.BiConsumer<K, V> action) {
                                    callback.run(); super.contents(action);
                                }
                            };
                        }
                    }).build();
            }
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            calls.set(0);
            final var policy = guard(context);
            final boolean before = policy.allows(request(PrebuiltComponent.class));
            final boolean after = policy.allowsAfterRedefinition(request(PrebuiltComponent.class));
            assertAll(() -> assertEquals(0, calls.get(), "inspection must not execute unknown cache traversal"),
                () -> assertEquals(0, creations.get(), "inspection must not create a lazy bean"),
                () -> assertFalse(before, "unknown cache implementation must veto"),
                () -> assertFalse(after, "unknown cache implementation must veto post-check"));
        }
    }

    private static Object formatOverrideMapper(final int version, final boolean defaults,
        final com.fasterxml.jackson.annotation.JsonFormat.Value format) {
        if (version == 2) {
            final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.configOverride(java.util.Date.class).setFormat(format);
            return mapper;
        }
        final var builder = tools.jackson.databind.json.JsonMapper.builder();
        return (defaults ? builder.defaultFormat(format)
            : builder.withConfigOverride(java.util.Date.class, override -> override.setFormat(format))).build();
    }

    private static Object subtypeResolverMapper(final int version, final RetainedConfigurationWriter state) {
        if (version == 2) {
            final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.setSubtypeResolver(new RetainingSubtypeResolver2(state));
            return mapper;
        }
        return tools.jackson.databind.json.JsonMapper.builder().subtypeResolver(new RetainingSubtypeResolver3(state)).build();
    }

    @ParameterizedTest @ValueSource(strings = {"format-2", "format-3", "defaultFormat-3", "subtype-2", "subtype-3"})
    void retainedFormatOrSubtypeWriterVetoesWithoutCallbacks(final String scenario) throws Exception {
        retainedFormatOrSubtypeProbe(scenario, false);
    }

    static void retainedFormatOrSubtypeProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final boolean subtype = scenario.startsWith("subtype-");
        final var state = new RetainedConfigurationWriter(version);
        final Object mapper = subtype ? subtypeResolverMapper(version, state) : formatOverrideMapper(version,
            scenario.startsWith("defaultFormat-"), com.fasterxml.jackson.annotation.JsonFormat.Value
                .forShape(com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING).withTimeZone(new RetainingTimeZone(state)));
        final Object retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained, "fixture must prefetch a component codec outside inspected caches");
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var getter = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded", "()I", null, null);
                    getter.visitCode();
                    getter.visitInsn(org.objectweb.asm.Opcodes.ICONST_1);
                    getter.visitInsn(org.objectweb.asm.Opcodes.IRETURN);
                    getter.visitMaxs(1, 1);
                    getter.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            state.calls.set(0);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, state.calls.get(), "inspection must not execute zone, resolution, copy or snapshot callbacks");
            assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertFalse(json(state.writer, new PrebuiltComponent()).contains("\"added\""));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":1"));
                final var freshState = new RetainedConfigurationWriter(version);
                final Object fresh = subtype ? subtypeResolverMapper(version, freshState) : formatOverrideMapper(version,
                    scenario.startsWith("defaultFormat-"), com.fasterxml.jackson.annotation.JsonFormat.Value
                        .forShape(com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
                        .withTimeZone(new RetainingTimeZone(freshState)));
                final Object value = subtype ? new SubtypeDecision() : new java.util.Date(0);
                final String staleJson = json(mapper, value);
                final String freshJson = json(fresh, value);
                assertTrue(state.calls.get() > 0, "first serialization must consult retained writer through callback");
                assertNotEquals(freshJson, staleJson, "retained writer must produce stale serving decisions");
                assertTrue(freshJson.contains(subtype ? "\"@type\":\"new\"" : "+01:00"), freshJson);
                assertTrue(subtype ? staleJson.contains("\"@type\":\"old\"") : !staleJson.contains("+01:00"), staleJson);
            }
            assertAll(() -> assertFalse(before, scenario + " retains an unchecked writer"),
                () -> assertFalse(after, scenario + " post-check must veto retained writer"));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void formatOverridesWithAbsentOrStandardZonesStayEligible(final int version, final boolean absent) throws Exception {
        final var format = com.fasterxml.jackson.annotation.JsonFormat.Value.forShape(
            com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
            .withTimeZone(absent ? null : java.util.TimeZone.getTimeZone("UTC"));
        for (final boolean defaults : version == 2 ? List.of(false) : List.of(false, true)) {
            final Object mapper = formatOverrideMapper(version, defaults, format);
            try (var context = new GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("mapper", mapper);
                context.refresh();
                assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
                assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
            }
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    void customFormatZoneVetoesInEitherConfig(final int version, final String config) throws Exception {
        final Object mapper = mapper(version);
        final var state = new RetainedConfigurationWriter(version);
        final Object configured = formatOverrideMapper(version, false, com.fasterxml.jackson.annotation.JsonFormat.Value
            .forShape(com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING).withTimeZone(new RetainingTimeZone(state)));
        setCacheField(cacheField(mapper, "_" + config + "Config"), "_configOverrides",
            cacheField(cacheField(configured, "_" + config + "Config"), "_configOverrides"));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            state.calls.set(0);
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
            assertEquals(0, state.calls.get());
        }
    }

    @ParameterizedTest @CsvSource({"2,container", "3,container", "2,override", "3,override", "2,format", "3,format",
        "2,overrides", "3,overrides"})
    void unknownFormatOverrideImplementationsVetoWithoutCallbacks(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final var calls = new AtomicInteger();
        final Object overrides = cacheField(cacheField(mapper, "_serializationConfig"), "_configOverrides");
        final Object override = version == 2 ? new com.fasterxml.jackson.databind.cfg.MutableConfigOverride() {
            private static final long serialVersionUID = 1L;
            @Override public com.fasterxml.jackson.annotation.JsonFormat.Value getFormat() {
                calls.incrementAndGet(); throw new AssertionError("getFormat");
            }
        } : new tools.jackson.databind.cfg.MutableConfigOverride() {
            private static final long serialVersionUID = 1L;
            @Override public com.fasterxml.jackson.annotation.JsonFormat.Value getFormat() {
                calls.incrementAndGet(); throw new AssertionError("getFormat");
            }
        };
        if (kind.equals("container")) {
            final Object map = java.lang.reflect.Proxy.newProxyInstance(mapper.getClass().getClassLoader(),
                new Class<?>[] {java.util.Map.class}, (proxy, method, arguments) -> {
                    calls.incrementAndGet(); throw new AssertionError("override map " + method);
                });
            setCacheField(overrides, "_overrides", map);
        } else if (kind.equals("override")) {
            final var entries = new java.util.HashMap<Class<?>, Object>();
            entries.put(java.util.Date.class, override);
            setCacheField(overrides, "_overrides", entries);
        } else if (kind.equals("format")) {
            final var format = new com.fasterxml.jackson.annotation.JsonFormat.Value() {
                private static final long serialVersionUID = 1L;
                @Override public java.util.TimeZone getTimeZone() {
                    calls.incrementAndGet(); throw new AssertionError("getTimeZone");
                }
            };
            final Object standard = version == 2 ? new com.fasterxml.jackson.databind.cfg.MutableConfigOverride().setFormat(format)
                : new tools.jackson.databind.cfg.MutableConfigOverride().setFormat(format);
            final var entries = new java.util.HashMap<Class<?>, Object>();
            entries.put(java.util.Date.class, standard);
            setCacheField(overrides, "_overrides", entries);
        } else {
            final Object custom = version == 2 ? new com.fasterxml.jackson.databind.cfg.ConfigOverrides() {
                private static final long serialVersionUID = 1L;
            } : new tools.jackson.databind.cfg.ConfigOverrides() {
                private static final long serialVersionUID = 1L;
            };
            setCacheField(cacheField(mapper, "_serializationConfig"), "_configOverrides", custom);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
            assertEquals(0, calls.get());
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization", "2,deserialization", "3,serialization", "3,deserialization"})
    void customSubtypeResolverVetoesInEitherConfig(final int version, final String config) throws Exception {
        final Object mapper = mapper(version);
        final var state = new RetainedConfigurationWriter(version);
        final Object configured = subtypeResolverMapper(version, state);
        setCacheField(cacheField(mapper, "_" + config + "Config"), "_subtypeResolver",
            cacheField(cacheField(configured, "_" + config + "Config"), "_subtypeResolver"));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            state.calls.set(0);
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
            assertEquals(0, state.calls.get());
        }
    }

    private static Object configurationWriterMapper(final int version, final String kind,
        final RetainedConfigurationWriter state) {
        if (version == 2) {
            final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            if (kind.equals("visibility")) { return mapper.setVisibility(new RetainingVisibility2(state)); }
            mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
            return kind.equals("timeZone") ? mapper.setDateFormat(new com.fasterxml.jackson.databind.util.StdDateFormat())
                .setTimeZone(new RetainingTimeZone(state))
                : mapper.setDateFormat(new com.fasterxml.jackson.databind.util.StdDateFormat()
                    .withTimeZone(new RetainingTimeZone(state)));
        }
        final var builder = tools.jackson.databind.json.JsonMapper.builder();
        if (kind.equals("visibility")) { return builder.changeDefaultVisibility(ignored -> new RetainingVisibility3(state)).build(); }
        return kind.equals("timeZone") ? builder.defaultDateFormat(new tools.jackson.databind.util.StdDateFormat())
            .defaultTimeZone(new RetainingTimeZone(state)).build()
            : builder.defaultDateFormat(new tools.jackson.databind.util.StdDateFormat()
                .withTimeZone(new RetainingTimeZone(state))).build();
    }

    static void retainedVisibilityOrTimeZoneProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final String kind = scenario.substring(0, scenario.indexOf('-'));
        final var state = new RetainedConfigurationWriter(version);
        final Object mapper = configurationWriterMapper(version, kind, state);
        final Object retained = cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer");
        assertNotNull(retained, "fixture must prefetch a component codec outside inspected caches");
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "I", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            state.calls.set(0);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(0, state.calls.get(), "inspection must not execute checker or zone callbacks, including clone/equals");
            assertSame(retained, cacheField(cacheField(state.writer, "_prefetch"), "valueSerializer"));
            if (mutate) {
                assertEquals("{\"value\":\"old\"}", json(state.writer, new PrebuiltComponent()));
                assertTrue(json(mapper(version), new PrebuiltComponent()).contains("\"added\":0"));
                final Object fresh = configurationWriterMapper(version, kind, new RetainedConfigurationWriter(version));
                final Object value = kind.equals("visibility") ? new VisibilityDecision() : new java.util.Date(0);
                final String staleJson = json(mapper, value);
                final String freshJson = json(fresh, value);
                assertTrue(state.calls.get() > 0, "serving must actually consult retained writer through callback");
                assertNotEquals(freshJson, staleJson, "retained writer must produce stale serving decisions");
                if (kind.equals("visibility")) {
                    assertFalse(staleJson.contains("selected"), staleJson);
                    assertTrue(freshJson.contains("\"selected\":2"), freshJson);
                } else {
                    assertTrue(freshJson.contains("+01:00"), freshJson);
                    assertFalse(staleJson.contains("+01:00"), staleJson);
                }
            }
            assertAll(() -> assertFalse(before, scenario + " retains an unchecked writer"),
                () -> assertFalse(after, scenario + " post-check must veto retained writer"));
        }
    }

    @ParameterizedTest @CsvSource({"2,serialization,visibility", "2,deserialization,visibility",
        "3,serialization,visibility", "3,deserialization,visibility", "2,serialization,timeZone",
        "2,deserialization,timeZone", "3,serialization,timeZone", "3,deserialization,timeZone",
        "2,serialization,formatterZone", "2,deserialization,formatterZone",
        "3,serialization,formatterZone", "3,deserialization,formatterZone"})
    void customVisibilityAndTimeZonesVetoInEitherConfig(final int version, final String config, final String kind)
        throws Exception {
        final Object mapper = mapper(version);
        final var state = new RetainedConfigurationWriter(version);
        final Object configured = configurationWriterMapper(version, kind, state);
        final Object target = cacheField(mapper, "_" + config + "Config");
        final Object source = cacheField(configured, "_" + config + "Config");
        if (kind.equals("visibility")) {
            setCacheField(target, "_configOverrides", cacheField(source, "_configOverrides"));
        } else {
            // Isolate the two retained-zone slots, so checking just one cannot satisfy this test.
            final java.text.DateFormat formatter = version == 2 ? new com.fasterxml.jackson.databind.util.StdDateFormat()
                : new tools.jackson.databind.util.StdDateFormat();
            final Object replacement = target.getClass().getMethod("with", java.text.DateFormat.class)
                .invoke(target, formatter);
            setCacheField(mapper, "_" + config + "Config", replacement);
            final Object base = cacheField(replacement, "_base");
            setCacheField(base, kind.equals("timeZone") ? "_timeZone" : "_dateFormat",
                cacheField(cacheField(source, "_base"), kind.equals("timeZone") ? "_timeZone" : "_dateFormat"));
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            state.calls.set(0);
            assertAll(() -> assertFalse(guard(context).allows(request(PrebuiltComponent.class))),
                () -> assertFalse(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class))));
            assertEquals(0, state.calls.get());
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void exactStandardVisibilityAndAbsentOrStandardZonesStayEligible(final int version, final boolean absent)
        throws Exception {
        final Object mapper = version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper().setVisibility(
            com.fasterxml.jackson.databind.introspect.VisibilityChecker.Std.defaultInstance()
                .withFieldVisibility(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY))
            : tools.jackson.databind.json.JsonMapper.builder().changeDefaultVisibility(checker -> checker
                .withFieldVisibility(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY)).build();
        for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
            // Give each fixture its own base/formatter, never modify Jackson's shared defaults.
            final Object configuration = cacheField(mapper, config);
            final Object base = cacheField(configuration, "_base");
            final var field = base.getClass().getDeclaredField("DEFAULT_TIMEZONE");
            field.setAccessible(true);
            final Object zone = absent ? null : field.get(null);
            final java.text.DateFormat formatter = version == 2 ? new com.fasterxml.jackson.databind.util.StdDateFormat()
                : new tools.jackson.databind.util.StdDateFormat();
            setCacheField(formatter, "_timezone", zone);
            // with(DateFormat) creates a private BaseSettings even when the default base is shared.
            final Object replacement = configuration.getClass().getMethod("with", java.text.DateFormat.class)
                .invoke(configuration, formatter);
            setCacheField(mapper, config, replacement);
            setCacheField(cacheField(replacement, "_base"), "_timeZone", zone);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void defaultOrNullDateFormatsStayEligible(final int version, final boolean absent) throws Exception {
        final Object mapper = mapper(version);
        for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
            final Object base = cacheField(cacheField(mapper, config), "_base");
            assertEquals((version == 2 ? "com.fasterxml.jackson" : "tools.jackson") + ".databind.util.StdDateFormat",
                cacheField(base, "_dateFormat").getClass().getName());
        }
        if (absent) {
            for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
                setCacheField(cacheField(cacheField(mapper, config), "_base"), "_dateFormat", null);
            }
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"reader-2", "reader-3", "moduleResolver-2"})
    void roundTwentyTwoRetainedDeserializationStateVetoes(final String scenario) throws Exception {
        roundTwentyTwoProbe(scenario, false);
    }

    @ParameterizedTest @ValueSource(strings = {"injectable-2", "injectable-3"})
    void roundTwentyThreeInjectableReaderVetoes(final String scenario) throws Exception {
        roundTwentyTwoProbe(scenario, false);
    }

    @ParameterizedTest @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void roundTwentyThreeCustomMixInResolverIsNeverExecuted(final int version, final boolean emptyCaches) throws Exception {
        final Object mapper = mapper(version);
        if (!emptyCaches) { json(mapper, new PrebuiltComponent()); }
        final var calls = new AtomicInteger();
        final Object resolver = version == 2
            ? new com.fasterxml.jackson.databind.introspect.SimpleMixInResolver(null) {
                private static final long serialVersionUID = 1L;
                @Override public Class<?> findMixInClassFor(final Class<?> type) {
                    calls.incrementAndGet();
                    return null;
                }
            } : new tools.jackson.databind.introspect.MixInHandler(null) {
                private static final long serialVersionUID = 1L;
                @Override public Class<?> findMixInClassFor(final Class<?> type) {
                    calls.incrementAndGet();
                    return null;
                }
            };
        if (version == 2) {
            ((com.fasterxml.jackson.databind.ObjectMapper) mapper).setMixInResolver(
                (com.fasterxml.jackson.databind.introspect.ClassIntrospector.MixInResolver) resolver);
        } else {
            for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
                setCacheField(cacheField(mapper, config), "_mixIns",
                    new tools.jackson.databind.introspect.MixInHandler(
                        (tools.jackson.databind.introspect.MixInResolver) resolver));
            }
        }
        try (var context = new GenericApplicationContext()) {
            final var creations = new AtomicInteger();
            context.registerBean("lazy", Object.class, () -> {
                creations.incrementAndGet();
                return new Object();
            }, definition -> definition.setLazyInit(true));
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(request(Other.class));
            final boolean after = policy.allowsAfterRedefinition(request(Other.class));
            assertAll(() -> assertEquals(0, calls.get(), "inspection must not execute a custom mix-in resolver"),
                () -> assertEquals(0, creations.get(), "inspection must not instantiate lazy beans"),
                () -> assertFalse(before, "opaque resolver must veto even with empty caches"),
                () -> assertFalse(after, "opaque resolver must veto after mutation"));
        }
    }

    @ParameterizedTest @CsvSource({"2,empty", "3,empty", "2,opaqueMap", "3,opaqueMap",
        "2,local", "3,local", "2,cycle", "3,cycle"})
    void roundTwentyThreePassiveContainerControls(final int version, final String kind) throws Exception {
        final Object mapper = mapper(version);
        final var calls = new AtomicInteger();
        final java.util.Map<String, Object> values = kind.equals("opaqueMap")
            ? new java.util.HashMap<>() {
                private static final long serialVersionUID = 1L;
                @Override public boolean isEmpty() {
                    calls.incrementAndGet();
                    throw new AssertionError("inspection must not execute an opaque container");
                }
            } : new java.util.HashMap<>();
        setCacheField(mapper, "_injectableValues", version == 2
            ? new com.fasterxml.jackson.databind.InjectableValues.Std(values)
            : new tools.jackson.databind.InjectableValues.Std(values));
        for (final String config : List.of("_serializationConfig", "_deserializationConfig")) {
            final Object resolver = version == 2
                ? new com.fasterxml.jackson.databind.introspect.SimpleMixInResolver(null)
                : new tools.jackson.databind.introspect.MixInHandler(null);
            if (kind.equals("cycle")) { setCacheField(resolver, "_overrides", resolver); }
            if (kind.equals("local")) {
                final Object key = version == 2 ? new com.fasterxml.jackson.databind.type.ClassKey(PrebuiltComponent.class)
                    : new tools.jackson.databind.type.ClassKey(PrebuiltComponent.class);
                final var mappings = new java.util.HashMap<Object, Class<?>>();
                mappings.put(key, WrapperMixIn.class);
                setCacheField(resolver, "_localMixIns", mappings);
            }
            setCacheField(cacheField(mapper, config), "_mixIns", resolver);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            assertEquals(kind.equals("empty"), policy.allows(request(Other.class)));
            assertEquals(kind.equals("empty"), policy.allowsAfterRedefinition(request(Other.class)));
            assertEquals(0, calls.get());
        }
    }

    static void roundTwentyTwoProbe(final String scenario, final boolean mutate) throws Exception {
        final boolean jackson2 = scenario.endsWith("2");
        final boolean moduleResolver = scenario.startsWith("moduleResolver");
        final boolean customContext = scenario.startsWith("context");
        final var retainingContext = customContext && jackson2 ? new RetainingDeserializationContext() : null;
        final var retainingContexts3 = customContext && !jackson2 ? new RetainingDeserializationContexts3() : null;
        final Object mapper = customContext ? jackson2
            ? new com.fasterxml.jackson.databind.ObjectMapper(null, null, retainingContext)
            : tools.jackson.databind.json.JsonMapper.builder().deserializationContexts(retainingContexts3)
                .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()
            : jackson2 ? new com.fasterxml.jackson.databind.ObjectMapper()
            .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            : tools.jackson.databind.json.JsonMapper.builder()
                .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        final Object reader = mapper.getClass().getMethod("readerFor", Class.class).invoke(mapper, PrebuiltComponent.class);
        final Object deserializer = cacheField(reader, "_rootDeserializer");
        assertNotNull(deserializer, "reader must retain a prefetched deserializer");
        if (customContext) {
            mapper.getClass().getMethod("readValue", String.class, Class.class)
                .invoke(mapper, "{\"value\":\"old\"}", PrebuiltComponent.class);
            assertSame(deserializer, jackson2 ? retainingContext.retained.get() : retainingContexts3.retained.get());
            (jackson2 ? retainingContext.calls : retainingContexts3.calls).set(0);
        }
        final var calls = new AtomicInteger();
        final Object holder;
        final Object retainedReader;
        if (moduleResolver) {
            final var source = (com.fasterxml.jackson.databind.ObjectMapper) mapper;
            final var resolved = source.getTypeFactory().constructCollectionType(java.util.ArrayList.class, PrebuiltComponent.class)
                .withContentValueHandler(deserializer);
            final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
            module.setAbstractTypes(new com.fasterxml.jackson.databind.module.SimpleAbstractTypeResolver() {
                private static final long serialVersionUID = 1L;
                private final com.fasterxml.jackson.databind.JavaType retainedType = resolved;
                @Override public com.fasterxml.jackson.databind.JavaType findTypeMapping(
                    final com.fasterxml.jackson.databind.DeserializationConfig config, final com.fasterxml.jackson.databind.JavaType type) {
                    calls.incrementAndGet();
                    throw new AssertionError("resolver must not execute: " + retainedType);
                }
            });
            holder = module;
            // Read the retained handler directly without registering or executing the resolver.
            retainedReader = source.readerFor(resolved);
        } else if (scenario.startsWith("injectable")) {
            final Object injectables = jackson2
                ? new com.fasterxml.jackson.databind.InjectableValues.Std().addValue("reader", reader)
                : new tools.jackson.databind.InjectableValues.Std().addValue("reader", reader);
            setCacheField(mapper, "_injectableValues", injectables);
            // Only the mapper is a singleton; its injectable state is the reader's sole owner.
            holder = mapper;
            retainedReader = reader;
        } else {
            holder = reader;
            retainedReader = reader;
        }
        if (jackson2) { ((com.fasterxml.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        else { ((tools.jackson.databind.ObjectMapper) mapper).clearCaches(); }
        assertTrue(((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).isEmpty());
        final Object contexts = cacheField(mapper, jackson2 ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        final var entries = new AtomicInteger();
        cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
            (java.util.function.BiConsumer<Object, Object>) (key, value) -> entries.incrementAndGet());
        assertEquals(0, entries.get(), "mapper deserializer cache must be empty");
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var input = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(input, 0);
            input.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        final var creations = new AtomicInteger();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            if (!customContext) { context.getBeanFactory().registerSingleton("holder", holder); }
            if (moduleResolver) {
                context.registerBean("lazyMapper", Object.class, () -> {
                    creations.incrementAndGet();
                    return new com.fasterxml.jackson.databind.ObjectMapper()
                        .registerModule((com.fasterxml.jackson.databind.Module) holder);
                }, definition -> definition.setLazyInit(true));
            }
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            if (customContext) {
                assertEquals(0, (jackson2 ? retainingContext.calls : retainingContexts3.calls).get(),
                    "inspection must not execute the custom context");
                assertSame(deserializer, jackson2 ? retainingContext.retained.get() : retainingContexts3.retained.get(),
                    "inspection must not clear retained context state");
            }
            if (mutate) {
                final String json = "{\"value\":\"old\",\"added\":\"new\"}";
                if (customContext && jackson2) {
                    assertThrows(com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException.class,
                        () -> ((com.fasterxml.jackson.databind.ObjectMapper) mapper).readValue(json, PrebuiltComponent.class));
                    final Object fresh = new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, PrebuiltComponent.class);
                    assertEquals("new", PrebuiltComponent.class.getField("added").get(fresh));
                } else {
                    final Object stale = customContext
                        ? ((tools.jackson.databind.ObjectMapper) mapper).readValue(json, PrebuiltComponent.class)
                        : retainedReader instanceof com.fasterxml.jackson.databind.ObjectReader retained
                        ? retained.readValue(moduleResolver ? "[" + json + "]" : json)
                        : ((tools.jackson.databind.ObjectReader) retainedReader).readValue(json);
                    final Object staleBean = moduleResolver ? ((List<?>) stale).getFirst() : stale;
                    final Object fresh = jackson2 ? new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, PrebuiltComponent.class)
                        : tools.jackson.databind.json.JsonMapper.builder().build().readValue(json, PrebuiltComponent.class);
                    assertNull(PrebuiltComponent.class.getField("added").get(staleBean), "retained deserializer ignores added field");
                    assertEquals("new", PrebuiltComponent.class.getField("added").get(fresh));
                }
            }
            assertEquals(0, calls.get(), "inspection and stale-state proof must not execute resolvers");
            assertEquals(0, creations.get(), "inspection must not create the lazy mapper");
            assertSame(deserializer, cacheField(reader, "_rootDeserializer"), "inspection must not mutate retained state");
            assertAll(() -> assertFalse(before, scenario + " retains deserializer outside mapper caches"),
                () -> assertFalse(after, scenario + " post-check must veto retained deserializer"));
        }
    }

    @Test
    void roundTwentyFourCustomContextRetainsRootDeserializer() throws Exception {
        roundTwentyTwoProbe("context-2", false);
    }

    @Test
    void roundTwentyFiveCustomContextRetainsRootDeserializer() throws Exception {
        roundTwentyTwoProbe("context-3", false);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void roundTwentyFiveEmptyContextImplementationControls(final boolean custom) throws Exception {
        final var builder = tools.jackson.databind.json.JsonMapper.builder();
        if (custom) { builder.deserializationContexts(new RetainingDeserializationContexts3()); }
        final var mapper = builder.build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertEquals(!custom, policy.allows(request(Other.class))),
                () -> assertEquals(!custom, policy.allowsAfterRedefinition(request(Other.class))));
        }
    }

    @Test
    void customSerializationContextsRetainRootSerializerAfterEviction() throws Exception {
        final var contexts = new RetainingSerializationContexts3();
        final var mapper = tools.jackson.databind.json.JsonMapper.builder().serializationContexts(contexts).build();
        evictSharedSerializers(mapper, new Dto(), true);
        final Object retained = contexts.retained.get();
        assertNotNull(retained);
        contexts.calls.set(0);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(request(Dto.class));
            final boolean after = policy.allowsAfterRedefinition(request(Dto.class));
            assertEquals(0, contexts.calls.get(), "inspection must not execute custom serialization contexts");
            assertSame(retained, contexts.retained.get(), "inspection must not clear custom retained state");
            assertAll(() -> assertFalse(before, "custom context retains root serializer"),
                () -> assertFalse(after, "post-check must veto custom context"));
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void readOnlySerializerSnapshotVetoesAfterSharedCacheEviction(final int version) throws Exception {
        final Object mapper = mapper(version);
        final Object snapshot = evictSharedSerializers(mapper, new Dto(), false);
        final Object serializer = snapshot.getClass().getMethod("untypedValueSerializer", Class.class).invoke(snapshot, Dto.class);
        assertNotNull(serializer, "snapshot must retain the evicted DTO serializer");
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(request(Dto.class));
            final boolean after = policy.allowsAfterRedefinition(request(Dto.class));
            assertSame(snapshot, ((AtomicReference<?>) cacheField(serializerCache(mapper), "_readOnlyMap")).get());
            assertSame(serializer, snapshot.getClass().getMethod("untypedValueSerializer", Class.class).invoke(snapshot, Dto.class));
            assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
            assertTrue(policy.allows(request(Other.class)), "disjoint classes remain eligible");
            assertAll(() -> assertFalse(before, "read-only snapshot retains evicted serializer"),
                () -> assertFalse(after, "post-check must inspect retained snapshot"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void emptySerializationContextImplementationControls(final boolean custom) throws Exception {
        final var builder = tools.jackson.databind.json.JsonMapper.builder();
        if (custom) { builder.serializationContexts(new RetainingSerializationContexts3()); }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", builder.build());
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertEquals(!custom, policy.allows(request(Other.class))),
                () -> assertEquals(!custom, policy.allowsAfterRedefinition(request(Other.class))));
        }
    }

    private static Object serializerCache(final Object mapper) throws Exception {
        final boolean jackson2 = mapper instanceof com.fasterxml.jackson.databind.ObjectMapper;
        return cacheField(cacheField(mapper, jackson2 ? "_serializerProvider" : "_serializationContexts"),
            jackson2 ? "_serializerCache" : "_cache");
    }

    private static Object evictSharedSerializers(final Object mapper, final Object value, final boolean custom) throws Exception {
        assertEquals("{\"value\":\"old\"}", json(mapper, value));
        if (custom) {
            ((tools.jackson.databind.ObjectMapper) mapper).clearCaches();
            assertNull(((AtomicReference<?>) cacheField(serializerCache(mapper), "_readOnlyMap")).get(),
                "custom context must be the sole retained serializer owner");
        } else {
            // Materialize the immutable snapshot, then simulate expiry/CacheProvider eviction of shared entries only.
            serializerCache(mapper).getClass().getMethod("getReadOnlyLookupMap").invoke(serializerCache(mapper));
            final Object shared = cacheField(serializerCache(mapper), "_sharedMap");
            shared.getClass().getMethod("clear").invoke(shared);
        }
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        return ((AtomicReference<?>) cacheField(serializerCache(mapper), "_readOnlyMap")).get();
    }

    private static final class RetainingSerializationContexts3
        extends tools.jackson.databind.cfg.SerializationContexts.DefaultImpl {
        private static final long serialVersionUID = 1L;
        private final AtomicReference<tools.jackson.databind.ValueSerializer<Object>> retained;
        private final AtomicInteger calls;

        RetainingSerializationContexts3() {
            retained = new AtomicReference<>();
            calls = new AtomicInteger();
        }

        private RetainingSerializationContexts3(final RetainingSerializationContexts3 source,
            final tools.jackson.core.TokenStreamFactory streams,
            final tools.jackson.databind.ser.SerializerFactory factory, final tools.jackson.databind.ser.SerializerCache cache) {
            super(streams, factory, cache);
            retained = source.retained;
            calls = source.calls;
        }

        @Override public tools.jackson.databind.cfg.SerializationContexts forMapper(final Object owner,
            final tools.jackson.core.TokenStreamFactory streams,
            final tools.jackson.databind.ser.SerializerFactory factory, final tools.jackson.databind.ser.SerializerCache cache) {
            calls.incrementAndGet();
            return new RetainingSerializationContexts3(this, streams, factory, cache);
        }

        @Override public tools.jackson.databind.ser.SerializationContextExt createContext(
            final tools.jackson.databind.SerializationConfig config, final tools.jackson.databind.cfg.GeneratorSettings settings) {
            calls.incrementAndGet();
            return new tools.jackson.databind.ser.SerializationContextExt(_streamFactory, config, settings, _serializerFactory, _cache) {
                @Override public void serializeValue(final tools.jackson.core.JsonGenerator generator, final Object value) {
                    calls.incrementAndGet();
                    if (retained.get() == null) { retained.set(findRootValueSerializer(value.getClass())); }
                    super.serializeValue(generator, value, constructType(value.getClass()), retained.get());
                }
            };
        }
    }

    private static final class RetainingDeserializationContexts3
        extends tools.jackson.databind.cfg.DeserializationContexts.DefaultImpl {
        private static final long serialVersionUID = 1L;
        private final AtomicReference<tools.jackson.databind.ValueDeserializer<Object>> retained;
        private final AtomicInteger calls;

        RetainingDeserializationContexts3() {
            retained = new AtomicReference<>();
            calls = new AtomicInteger();
        }

        private RetainingDeserializationContexts3(final RetainingDeserializationContexts3 source,
            final tools.jackson.core.TokenStreamFactory streams,
            final tools.jackson.databind.deser.DeserializerFactory factory,
            final tools.jackson.databind.deser.DeserializerCache cache) {
            super(streams, factory, cache);
            retained = source.retained;
            calls = source.calls;
        }

        @Override public tools.jackson.databind.cfg.DeserializationContexts forMapper(final Object owner,
            final tools.jackson.core.TokenStreamFactory streams,
            final tools.jackson.databind.deser.DeserializerFactory factory,
            final tools.jackson.databind.deser.DeserializerCache cache) {
            calls.incrementAndGet();
            return new RetainingDeserializationContexts3(this, streams, factory, cache);
        }

        @SuppressWarnings("unchecked")
        @Override public tools.jackson.databind.deser.DeserializationContextExt createContext(
            final tools.jackson.databind.DeserializationConfig config, final tools.jackson.core.FormatSchema schema,
            final tools.jackson.databind.InjectableValues injectables) {
            calls.incrementAndGet();
            return new tools.jackson.databind.deser.DeserializationContextExt(
                _streamFactory, _deserializerFactory, _cache, config, schema, injectables) {
                @Override public Object readRootValue(final tools.jackson.core.JsonParser parser,
                    final tools.jackson.databind.JavaType type,
                    final tools.jackson.databind.ValueDeserializer<Object> deserializer, final Object update) {
                    calls.incrementAndGet();
                    retained.compareAndSet(null, deserializer);
                    return super.readRootValue(parser, type, retained.get(), update);
                }
            };
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void roundTwentyFourEmptyContextImplementationControls(final boolean custom) throws Exception {
        final var mapper = custom ? new com.fasterxml.jackson.databind.ObjectMapper(null, null,
            new RetainingDeserializationContext()) : new com.fasterxml.jackson.databind.ObjectMapper();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            assertAll(() -> assertEquals(!custom, policy.allows(request(Other.class))),
                () -> assertEquals(!custom, policy.allowsAfterRedefinition(request(Other.class))));
        }
    }

    private static final class RetainingDeserializationContext
        extends com.fasterxml.jackson.databind.deser.DefaultDeserializationContext {
        private static final long serialVersionUID = 1L;
        private final AtomicReference<com.fasterxml.jackson.databind.JsonDeserializer<Object>> retained;
        private final AtomicInteger calls;

        RetainingDeserializationContext() {
            super(com.fasterxml.jackson.databind.deser.BeanDeserializerFactory.instance, null);
            retained = new AtomicReference<>();
            calls = new AtomicInteger();
        }

        private RetainingDeserializationContext(final RetainingDeserializationContext source,
            final com.fasterxml.jackson.databind.DeserializationConfig config,
            final com.fasterxml.jackson.core.JsonParser parser, final com.fasterxml.jackson.databind.InjectableValues injectables) {
            super(source, config, parser, injectables);
            retained = source.retained;
            calls = source.calls;
        }

        private RetainingDeserializationContext(final RetainingDeserializationContext source,
            final com.fasterxml.jackson.databind.deser.DeserializerFactory factory) {
            super(source, factory);
            retained = source.retained;
            calls = source.calls;
        }

        private RetainingDeserializationContext(final RetainingDeserializationContext source,
            final com.fasterxml.jackson.databind.cfg.CacheProvider caches) {
            super(source, caches);
            retained = source.retained;
            calls = source.calls;
        }

        @Override public RetainingDeserializationContext copy() { return new RetainingDeserializationContext(this, _factory); }
        @Override public RetainingDeserializationContext with(final com.fasterxml.jackson.databind.deser.DeserializerFactory factory) {
            return new RetainingDeserializationContext(this, factory);
        }
        @Override public RetainingDeserializationContext withCaches(final com.fasterxml.jackson.databind.cfg.CacheProvider caches) {
            return new RetainingDeserializationContext(this, caches);
        }
        @Override public RetainingDeserializationContext createInstance(final com.fasterxml.jackson.databind.DeserializationConfig config,
            final com.fasterxml.jackson.core.JsonParser parser, final com.fasterxml.jackson.databind.InjectableValues injectables) {
            calls.incrementAndGet();
            return new RetainingDeserializationContext(this, config, parser, injectables);
        }
        @Override public RetainingDeserializationContext createDummyInstance(final com.fasterxml.jackson.databind.DeserializationConfig config) {
            calls.incrementAndGet();
            return new RetainingDeserializationContext(this, config, null, null);
        }
        @Override public Object readRootValue(final com.fasterxml.jackson.core.JsonParser parser,
            final com.fasterxml.jackson.databind.JavaType type, final com.fasterxml.jackson.databind.JsonDeserializer<Object> deserializer,
            final Object update) throws java.io.IOException {
            calls.incrementAndGet();
            retained.compareAndSet(null, deserializer);
            return super.readRootValue(parser, type, retained.get(), update);
        }
    }

    private static void setCacheField(final Object owner, final String name, final Object value) throws Exception {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            try {
                final var field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(owner, value);
                return;
            } catch (final NoSuchFieldException absent) { }
        }
        throw new NoSuchFieldException(name);
    }

    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = com.fasterxml.jackson.databind.ser.BeanSerializer.class)
    public abstract static class HandlerMixIn { }

    private static final class RetainingHandler extends com.fasterxml.jackson.databind.cfg.HandlerInstantiator {
        private final com.fasterxml.jackson.databind.JsonSerializer<?> serializer;
        private final AtomicInteger calls = new AtomicInteger();
        RetainingHandler(final com.fasterxml.jackson.databind.JsonSerializer<?> serializer) { this.serializer = serializer; }
        @Override public com.fasterxml.jackson.databind.JsonSerializer<?> serializerInstance(
            final com.fasterxml.jackson.databind.SerializationConfig config,
            final com.fasterxml.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) {
            calls.incrementAndGet();
            assertSame(com.fasterxml.jackson.databind.ser.BeanSerializer.class, implementation);
            return serializer;
        }
        @Override public com.fasterxml.jackson.databind.JsonDeserializer<?> deserializerInstance(
            final com.fasterxml.jackson.databind.DeserializationConfig config,
            final com.fasterxml.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) {
            throw new AssertionError("inspection must not invoke handler");
        }
        @Override public com.fasterxml.jackson.databind.KeyDeserializer keyDeserializerInstance(
            final com.fasterxml.jackson.databind.DeserializationConfig config,
            final com.fasterxml.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) {
            throw new AssertionError("inspection must not invoke handler");
        }
        @Override public com.fasterxml.jackson.databind.jsontype.TypeResolverBuilder<?> typeResolverBuilderInstance(
            final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config,
            final com.fasterxml.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) {
            throw new AssertionError("inspection must not invoke handler");
        }
        @Override public com.fasterxml.jackson.databind.jsontype.TypeIdResolver typeIdResolverInstance(
            final com.fasterxml.jackson.databind.cfg.MapperConfig<?> config,
            final com.fasterxml.jackson.databind.introspect.Annotated annotated, final Class<?> implementation) {
            throw new AssertionError("inspection must not invoke handler");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"list", "map", "handler"})
    void roundSixteenRetainedSerializerVetoes(final String kind) throws Exception {
        roundSixteenProbe(kind, false);
    }

    @ParameterizedTest @ValueSource(strings = {"serialization", "deserialization"})
    void roundSixteenHandlerInEitherConfigVetoesWithoutExecution(final String config) throws Exception {
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final var handler = new RetainingHandler(null);
        if (config.equals("serialization")) {
            mapper.setConfig(mapper.getSerializationConfig().with(handler));
        } else {
            mapper.setConfig(mapper.getDeserializationConfig().with(handler));
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(request(Other.class));
            final boolean after = policy.allowsAfterRedefinition(request(Other.class));
            assertEquals(0, handler.calls.get());
            assertAll(() -> assertFalse(before, "configured handler must veto with empty caches"),
                () -> assertFalse(after, "post-check must inspect both configs"));
        }
    }

    @SuppressWarnings("removal")
    static void roundSixteenProbe(final String kind, final boolean mutate) throws Exception {
        final var source = new com.fasterxml.jackson.databind.ObjectMapper();
        final var retained = source.getSerializerProviderInstance().findValueSerializer(PrebuiltComponent.class);
        source.getSerializerProvider().flushCachedSerializers();
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final var handler = new RetainingHandler(retained);
        final Object holder;
        final AtomicInteger proxyCalls = new AtomicInteger();
        if (kind.equals("handler")) {
            mapper.setHandlerInstantiator(handler);
            mapper.addMixIn(PrebuiltComponent.class, HandlerMixIn.class);
            holder = mapper;
        } else {
            assertEquals("{\"value\":\"old\"}", mapper.writeValueAsString(new PrebuiltComponent()));
            final var converter = new MappingJackson2HttpMessageConverter(mapper);
            final var proxy = new org.springframework.aop.framework.ProxyFactory();
            proxy.setInterfaces(kind.equals("list") ? List.class : java.util.Map.class);
            proxy.setTargetSource(new org.springframework.aop.target.SingletonTargetSource(kind.equals("list")
                ? new java.util.ArrayList<>(List.of(converter)) : new java.util.HashMap<>(java.util.Map.of("mapper", mapper))));
            proxy.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
                proxyCalls.incrementAndGet();
                throw new AssertionError("inspection must not obtain collection target: " + invocation.getMethod());
            });
            if (kind.equals("list")) {
                final var adapter = new RequestMappingHandlerAdapter();
                final var field = RequestMappingHandlerAdapter.class.getDeclaredField("messageConverters");
                field.setAccessible(true);
                field.set(adapter, proxy.getProxy());
                holder = adapter;
            } else {
                final var field = org.springframework.http.converter.json.AbstractJackson2HttpMessageConverter.class
                    .getDeclaredField("objectMapperRegistrations");
                field.setAccessible(true);
                field.set(converter, proxy.getProxy());
                // Keep this mapper reachable only through the opaque registration map.
                converter.setObjectMapper(new com.fasterxml.jackson.databind.ObjectMapper());
                holder = converter;
            }
        }
        assertEquals(0, ((com.fasterxml.jackson.databind.ser.DefaultSerializerProvider)
            source.getSerializerProvider()).cachedSerializersCount());
        if (kind.equals("handler")) {
            assertEquals(0, ((com.fasterxml.jackson.databind.ser.DefaultSerializerProvider)
                mapper.getSerializerProvider()).cachedSerializersCount());
        }
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    final var getter = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded",
                        "()Ljava/lang/String;", null, null);
                    getter.visitCode();
                    getter.visitLdcInsn("new");
                    getter.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    getter.visitMaxs(1, 1);
                    getter.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", holder);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            final boolean after;
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
                after = policy.allowsAfterRedefinition(change);
            } else {
                after = policy.allowsAfterRedefinition(change);
            }
            assertEquals(0, handler.calls.get(), "inspection must not execute handler");
            assertEquals(0, proxyCalls.get(), "inspection must not traverse collection proxy");
            if (mutate) {
                final String stale = mapper.writeValueAsString(new PrebuiltComponent());
                assertFalse(stale.contains("added"), stale);
                final String fresh = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(new PrebuiltComponent());
                assertTrue(fresh.contains("\"added\":\"new\""), fresh);
                if (kind.equals("handler")) { assertEquals(1, handler.calls.get()); }
            }
            assertAll(() -> assertFalse(before, kind + " retains old serializer shape"),
                () -> assertFalse(after, kind + " post-check must veto retained state"));
        }
    }

    @Test
    void roundFifteenProviderRetainsDefaultKeySerializer() throws Exception {
        roundFifteenProbe(false);
    }

    static void roundFifteenProbe(final boolean mutate) throws Exception {
        final var source = new com.fasterxml.jackson.databind.ObjectMapper();
        final var retained = source.writerFor(PrebuiltComponent.class);
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.getSerializerProvider().setDefaultKeySerializer(
            new com.fasterxml.jackson.databind.JsonSerializer<Object>() {
                @Override public void serialize(final Object bean, final com.fasterxml.jackson.core.JsonGenerator generator,
                    final com.fasterxml.jackson.databind.SerializerProvider provider) throws java.io.IOException {
                    generator.writeFieldName(retained.writeValueAsString(bean));
                }
            });
        source.getSerializerProvider().flushCachedSerializers();
        assertEquals(0, ((com.fasterxml.jackson.databind.ser.DefaultSerializerProvider) mapper.getSerializerProvider()).cachedSerializersCount());
        assertEquals(0, ((com.fasterxml.jackson.databind.ser.DefaultSerializerProvider) source.getSerializerProvider()).cachedSerializersCount());
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, ShapeComparator.compare(previous, current))));
        assertTrue(ShapeComparator.compare(previous, current).structural());
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            final boolean after;
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
                after = policy.allowsAfterRedefinition(change);
                final var bean = new PrebuiltComponent();
                PrebuiltComponent.class.getField("added").set(bean, "new");
                final String stale = mapper.writeValueAsString(java.util.Map.of(bean, "value"));
                assertFalse(stale.contains("added"), stale);
                final var fresh = new com.fasterxml.jackson.databind.ObjectMapper();
                fresh.getSerializerProvider().setDefaultKeySerializer(new com.fasterxml.jackson.databind.JsonSerializer<Object>() {
                    @Override public void serialize(final Object value, final com.fasterxml.jackson.core.JsonGenerator generator,
                        final com.fasterxml.jackson.databind.SerializerProvider provider) throws java.io.IOException {
                        generator.writeFieldName(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value));
                    }
                });
                final String freshValue = fresh.writeValueAsString(bean);
                assertTrue(freshValue.contains("\"added\":\"new\""), freshValue);
                assertTrue(fresh.writeValueAsString(java.util.Map.of(bean, "value")).contains("added"));
            } else {
                after = policy.allowsAfterRedefinition(change);
            }
            assertFalse(before, "provider retains default key serializer after cache eviction");
            assertFalse(after, "post-check must inspect provider-owned serializers too");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"key", "nullKey", "nullValue"})
    void roundFifteenOpaqueProviderSerializersVetoWithoutExecution(final String slot) throws Exception {
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        final var serializer = new com.fasterxml.jackson.databind.JsonSerializer<Object>() {
            @Override public void serialize(final Object value, final com.fasterxml.jackson.core.JsonGenerator generator,
                final com.fasterxml.jackson.databind.SerializerProvider provider) {
                throw new AssertionError("inspection must not execute provider serializer");
            }
        };
        switch (slot) {
            case "key" -> mapper.getSerializerProvider().setDefaultKeySerializer(serializer);
            case "nullKey" -> mapper.getSerializerProvider().setNullKeySerializer(serializer);
            case "nullValue" -> mapper.getSerializerProvider().setNullValueSerializer(serializer);
            default -> throw new AssertionError(slot);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)), "opaque provider serializer must veto");
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"key", "nullKey", "nullValue"})
    void roundFifteenReadableProviderSerializersTrackDependencies(final String slot) throws Exception {
        final var source = new com.fasterxml.jackson.databind.ObjectMapper();
        final var serializer = source.getSerializerProviderInstance().findValueSerializer(PrebuiltComponent.class);
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        switch (slot) {
            case "key" -> mapper.getSerializerProvider().setDefaultKeySerializer(serializer);
            case "nullKey" -> mapper.getSerializerProvider().setNullKeySerializer(serializer);
            case "nullValue" -> mapper.getSerializerProvider().setNullValueSerializer(serializer);
            default -> throw new AssertionError(slot);
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            assertFalse(policy.allows(request(PrebuiltComponent.class)));
            assertFalse(policy.allowsAfterRedefinition(request(PrebuiltComponent.class)));
            assertTrue(policy.allows(request(Other.class)), "readable final provider codec is disjoint");
            assertTrue(policy.allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void roundFourteenRetainedKeyDeserializerVetoes(final int version, final boolean moduleOnly) throws Exception {
        roundFourteenProbe(version, moduleOnly, false);
    }

    private static RegisteredKey readRegisteredKey(final Object mapper, final int version) throws Exception {
        if (version == 2) {
            final var jackson = (com.fasterxml.jackson.databind.ObjectMapper) mapper;
            final java.util.Map<RegisteredKey, String> result = jackson.readValue("{\"key\":\"value\"}",
                jackson.getTypeFactory().constructMapType(java.util.Map.class, RegisteredKey.class, String.class));
            return result.keySet().iterator().next();
        }
        final var jackson = (tools.jackson.databind.ObjectMapper) mapper;
        final java.util.Map<RegisteredKey, String> result = jackson.readValue("{\"key\":\"value\"}",
            jackson.getTypeFactory().constructMapType(java.util.Map.class, RegisteredKey.class, String.class));
        return result.keySet().iterator().next();
    }

    static void roundFourteenProbe(final int version, final boolean moduleOnly, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        assertEquals("factory", readRegisteredKey(source, version).value);
        final Object deserializer = ((java.util.Map<?, ?>) cacheField(source, "_rootDeserializers")).values().iterator().next();
        final Object keyDeserializer = cacheField(deserializer, "_keyDeserializer");
        final Object module;
        final Object mapper;
        if (version == 2) {
            final var registration = new com.fasterxml.jackson.databind.module.SimpleModule();
            registration.addKeyDeserializer(RegisteredKey.class, (com.fasterxml.jackson.databind.KeyDeserializer) keyDeserializer);
            module = registration;
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(registration).build();
        } else {
            final var registration = new tools.jackson.databind.module.SimpleModule();
            registration.addKeyDeserializer(RegisteredKey.class, (tools.jackson.databind.KeyDeserializer) keyDeserializer);
            module = registration;
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(registration).build();
        }
        // Only the factory/module registration retains the old key creator, not a mapper codec cache.
        final Object contexts = cacheField(mapper, version == 2 ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        cache.getClass().getMethod("clear").invoke(cache);
        ((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).clear();
        final byte[] changedBytes;
        try (var resource = RegisteredKey.class.getResourceAsStream("/"
            + RegisteredKey.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    final var constructor = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "<init>",
                        "(Ljava/lang/String;)V", null, null);
                    constructor.visitCode();
                    constructor.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
                    constructor.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                    constructor.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
                    constructor.visitLdcInsn("constructor");
                    constructor.visitFieldInsn(org.objectweb.asm.Opcodes.PUTFIELD, reader.getClassName(), "value", "Ljava/lang/String;");
                    constructor.visitInsn(org.objectweb.asm.Opcodes.RETURN);
                    constructor.visitMaxs(2, 2);
                    constructor.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(RegisteredKey.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(RegisteredKey.class.getName(), Path.of("RegisteredKey.java"),
                true, Optional.of(RegisteredKey.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton(moduleOnly ? "module" : "mapper", moduleOnly ? module : mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            final boolean after;
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(RegisteredKey.class, changedBytes));
                after = policy.allowsAfterRedefinition(change);
                assertEquals("constructor", readRegisteredKey(mapper(version), version).value, "fresh mapper sees new String constructor");
                assertEquals("factory", readRegisteredKey(mapper, version).value, "registered key deserializer retains old static factory");
            } else {
                after = policy.allowsAfterRedefinition(change);
            }
            assertFalse(before, "registration retains old key creator metadata with empty caches");
            assertFalse(after, "post-check must also veto retained key creator metadata");
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void roundFourteenOpaqueKeyDeserializerVetoesWithoutExecution(final int version, final boolean moduleOnly) throws Exception {
        final Object module;
        final Object mapper;
        if (version == 2) {
            final var registration = new com.fasterxml.jackson.databind.module.SimpleModule();
            registration.addKeyDeserializer(RegisteredKey.class, new com.fasterxml.jackson.databind.KeyDeserializer() {
                @Override public Object deserializeKey(final String key, final com.fasterxml.jackson.databind.DeserializationContext context) {
                    throw new AssertionError("inspection must not execute key deserializer");
                }
            });
            module = registration;
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(registration).build();
        } else {
            final var registration = new tools.jackson.databind.module.SimpleModule();
            registration.addKeyDeserializer(RegisteredKey.class, new tools.jackson.databind.KeyDeserializer() {
                @Override public Object deserializeKey(final String key, final tools.jackson.databind.DeserializationContext context) {
                    throw new AssertionError("inspection must not execute key deserializer");
                }
            });
            module = registration;
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(registration).build();
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton(moduleOnly ? "module" : "mapper", moduleOnly ? module : mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)), "opaque key state cannot prove disjointness");
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void roundThirteenRetainedValueInstantiatorVetoes(final int version, final boolean moduleOnly) throws Exception {
        roundThirteenProbe(version, moduleOnly, false);
    }

    static void roundThirteenProbe(final int version, final boolean moduleOnly, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        source.getClass().getMethod("readValue", String.class, Class.class).invoke(source, "{}", InstantiatedComponent.class);
        final Object deserializer = ((java.util.Map<?, ?>) cacheField(source, "_rootDeserializers")).values().iterator().next();
        final Object instantiator = cacheField(deserializer, "_valueInstantiator");
        final Object module;
        final Object mapper;
        if (version == 2) {
            final var registration = new com.fasterxml.jackson.databind.module.SimpleModule();
            registration.addValueInstantiator(InstantiatedComponent.class,
                (com.fasterxml.jackson.databind.deser.ValueInstantiator) instantiator);
            module = registration;
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(registration).build();
        } else {
            final var registration = new tools.jackson.databind.module.SimpleModule();
            registration.addValueInstantiator(InstantiatedComponent.class,
                (tools.jackson.databind.deser.ValueInstantiator) instantiator);
            module = registration;
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(registration).build();
        }
        // Registration alone retains the old constructor table, with no live mapper codec entries.
        final Object contexts = cacheField(mapper, version == 2 ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        cache.getClass().getMethod("clear").invoke(cache);
        ((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).clear();
        final byte[] changedBytes;
        try (var resource = InstantiatedComponent.class.getResourceAsStream("/"
            + InstantiatedComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    final var constructor = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null);
                    constructor.visitAnnotation("Lcom/fasterxml/jackson/annotation/JsonCreator;", true).visitEnd();
                    constructor.visitCode();
                    constructor.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
                    constructor.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                    constructor.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
                    constructor.visitVarInsn(org.objectweb.asm.Opcodes.ILOAD, 1);
                    constructor.visitFieldInsn(org.objectweb.asm.Opcodes.PUTFIELD, reader.getClassName(), "value", "I");
                    constructor.visitInsn(org.objectweb.asm.Opcodes.RETURN);
                    constructor.visitMaxs(2, 2);
                    constructor.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(InstantiatedComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(InstantiatedComponent.class.getName(), Path.of("InstantiatedComponent.java"),
                true, Optional.of(InstantiatedComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton(moduleOnly ? "module" : "mapper", moduleOnly ? module : mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            final boolean after;
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(InstantiatedComponent.class, changedBytes));
                after = policy.allowsAfterRedefinition(change);
                final Object fresh = mapper(version);
                final Object result = fresh.getClass().getMethod("readValue", String.class, Class.class)
                    .invoke(fresh, "7", InstantiatedComponent.class);
                assertEquals(7, ((InstantiatedComponent) result).value, "fresh mapper sees the new numeric creator");
                final var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> mapper.getClass().getMethod("readValue", String.class, Class.class)
                        .invoke(mapper, "7", InstantiatedComponent.class));
                assertTrue(failure.getCause().getMessage().contains("no int/Int-argument constructor/factory method"),
                    () -> failure.getCause().toString());
            } else {
                after = policy.allowsAfterRedefinition(change);
            }
            assertFalse(before, "registration retains old value-instantiator metadata with empty caches");
            assertFalse(after, "post-check must also veto retained value-instantiator metadata");
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void roundTwelveModuleRetainsPrebuiltCodec(final int version, final boolean deserializer) throws Exception {
        roundTwelveProbe(version, deserializer, false);
    }

    @SuppressWarnings("unchecked")
    static void roundTwelveProbe(final int version, final boolean deserializer, final boolean mutate) throws Exception {
        final Object source = mapper(version);
        final Object codec;
        if (deserializer) {
            source.getClass().getMethod("readValue", String.class, Class.class)
                .invoke(source, "{\"value\":\"old\"}", PrebuiltComponent.class);
            codec = ((java.util.Map<?, ?>) cacheField(source, "_rootDeserializers")).values().iterator().next();
        } else {
            assertEquals("{\"value\":\"old\"}", json(source, new PrebuiltComponent()));
            final Object contexts = cacheField(source, version == 2 ? "_serializerProvider" : "_serializationContexts");
            final Object cache = cacheField(cacheField(contexts, version == 2 ? "_serializerCache" : "_cache"), "_sharedMap");
            final var retained = new AtomicReference<Object>();
            cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
                (java.util.function.BiConsumer<Object, Object>) (key, value) -> {
                    try {
                        final Object raw = cacheField(key, "_class");
                        final Object type = cacheField(key, "_type");
                        if (raw == PrebuiltComponent.class || type != null
                            && type.getClass().getMethod("getRawClass").invoke(type) == PrebuiltComponent.class) {
                            retained.set(value);
                        }
                    } catch (final Exception failure) { throw new IllegalStateException(failure); }
                });
            codec = java.util.Objects.requireNonNull(retained.get(), "prebuilt BeanSerializer");
        }
        final Object mapper;
        if (version == 2) {
            final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
            if (deserializer) {
                module.addDeserializer(PrebuiltComponent.class,
                    (com.fasterxml.jackson.databind.JsonDeserializer<PrebuiltComponent>) codec);
            } else {
                module.addSerializer(PrebuiltComponent.class,
                    (com.fasterxml.jackson.databind.JsonSerializer<PrebuiltComponent>) codec);
            }
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        } else {
            final var module = new tools.jackson.databind.module.SimpleModule();
            if (deserializer) {
                module.addDeserializer(PrebuiltComponent.class, (tools.jackson.databind.ValueDeserializer<PrebuiltComponent>) codec);
            } else {
                module.addSerializer(PrebuiltComponent.class, (tools.jackson.databind.ValueSerializer<PrebuiltComponent>) codec);
            }
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        }
        // The factory registration is the only owner visible to discovery, not any shared codec map.
        final Object serialization = cacheField(mapper, version == 2 ? "_serializerProvider" : "_serializationContexts");
        final Object shared = cacheField(cacheField(serialization, version == 2 ? "_serializerCache" : "_cache"), "_sharedMap");
        shared.getClass().getMethod("clear").invoke(shared);
        ((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).clear();
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
                final var bean = new PrebuiltComponent();
                PrebuiltComponent.class.getField("added").set(bean, "new");
                assertEquals("{\"value\":\"old\"}", json(mapper, bean), "registered serializer still uses old shape");
                assertTrue(json(mapper(version), bean).contains("\"added\":\"new\""));
            }
            assertFalse(before, "factory registration retains prebuilt codec after shared-map eviction");
            assertFalse(policy.allowsAfterRedefinition(change));
            assertTrue(policy.allows(request(Other.class)), "readable final registration is disjoint");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundTwelveCustomSerializerFactoryVetoesWithEmptyCaches(final int version) throws Exception {
        final Object mapper;
        if (version == 2) {
            final var jackson2 = new com.fasterxml.jackson.databind.ObjectMapper();
            jackson2.setSerializerFactory(new com.fasterxml.jackson.databind.ser.BeanSerializerFactory(null) {
                private static final long serialVersionUID = 1L;
            });
            mapper = jackson2;
        } else {
            mapper = tools.jackson.databind.json.JsonMapper.builder().serializerFactory(
                new tools.jackson.databind.ser.BeanSerializerFactory(null) {
                    private static final long serialVersionUID = 1L;
                    @Override public tools.jackson.databind.ser.SerializerFactory withConfig(
                        final tools.jackson.databind.cfg.SerializerFactoryConfig config) { return this; }
                }).build();
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)));
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void roundTwelveOpaqueModuleCodecsVetoWithoutExecution(final int version, final boolean deserializer) throws Exception {
        final Object mapper;
        if (version == 2) {
            final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
            if (deserializer) {
                module.addDeserializer(PrebuiltComponent.class, new com.fasterxml.jackson.databind.JsonDeserializer<>() {
                    @Override public PrebuiltComponent deserialize(final com.fasterxml.jackson.core.JsonParser parser,
                        final com.fasterxml.jackson.databind.DeserializationContext context) {
                        throw new AssertionError("inspection must not execute deserializer");
                    }
                });
            } else {
                module.addSerializer(PrebuiltComponent.class, new com.fasterxml.jackson.databind.JsonSerializer<>() {
                    @Override public void serialize(final PrebuiltComponent value, final com.fasterxml.jackson.core.JsonGenerator generator,
                        final com.fasterxml.jackson.databind.SerializerProvider provider) {
                        throw new AssertionError("inspection must not execute serializer");
                    }
                });
            }
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        } else {
            final var module = new tools.jackson.databind.module.SimpleModule();
            if (deserializer) {
                module.addDeserializer(PrebuiltComponent.class, new tools.jackson.databind.ValueDeserializer<>() {
                    @Override public PrebuiltComponent deserialize(final tools.jackson.core.JsonParser parser,
                        final tools.jackson.databind.DeserializationContext context) {
                        throw new AssertionError("inspection must not execute deserializer");
                    }
                });
            } else {
                module.addSerializer(PrebuiltComponent.class, new tools.jackson.databind.ValueSerializer<>() {
                    @Override public void serialize(final PrebuiltComponent value, final tools.jackson.core.JsonGenerator generator,
                        final tools.jackson.databind.SerializationContext context) {
                        throw new AssertionError("inspection must not execute serializer");
                    }
                });
            }
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)), "opaque codec cannot prove disjointness");
            assertFalse(guard(context).allowsAfterRedefinition(request(Other.class)));
        }
    }

    @Test
    void roundElevenCachedClassIntrospectionVetoes() throws Exception {
        roundElevenProbe(false);
    }

    static void roundElevenProbe(final boolean mutate) throws Exception {
        final var introspector = new CachingClassIntrospector2();
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.setConfig(mapper.getSerializationConfig().with(introspector));
        mapper.setConfig(mapper.getDeserializationConfig().with(introspector));
        final var config = mapper.getSerializationConfig();
        final var type = mapper.constructType(IntrospectedComponent.class);
        final var description = config.introspect(type);
        assertEquals(List.of("value"), description.findProperties().stream().map(property -> property.getName()).toList());
        assertSame(description, config.introspect(type), "custom introspector retains the bean description without a codec");
        final byte[] changedBytes;
        try (var resource = IntrospectedComponent.class.getResourceAsStream("/"
            + IntrospectedComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                @Override public void visitEnd() {
                    super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = writer.toByteArray();
        }
        final var original = request(IntrospectedComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(IntrospectedComponent.class.getName(), Path.of("IntrospectedComponent.java"),
                true, Optional.of(IntrospectedComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.getBeanFactory().registerSingleton("component", new IntrospectedComponent());
            context.refresh();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                // Deliberately bypass the veto to demonstrate the stale custom cache on enhanced JBR.
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(IntrospectedComponent.class, changedBytes));
                final var bean = new IntrospectedComponent();
                IntrospectedComponent.class.getField("added").set(bean, "new");
                assertEquals("{\"value\":\"old\"}", mapper.writeValueAsString(bean));
                assertTrue(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(bean).contains("\"added\":\"new\""));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertFalse(before, "cached custom ClassIntrospector must veto before mutation");
            assertFalse(after, "cached custom ClassIntrospector must veto after mutation");
            assertSame(description, config.introspect(type), "inspection must not clear the unknown cache");
        }
    }

    @ParameterizedTest @CsvSource({"2,defaults", "3,defaults", "2,custom", "3,custom",
        "2,nullSerialization", "3,nullSerialization", "2,nullDeserialization", "3,nullDeserialization"})
    void roundElevenClassIntrospectorsFailClosed(final int version, final String kind) throws Exception {
        final Object mapper;
        if (version == 2) {
            final var jackson2 = new com.fasterxml.jackson.databind.ObjectMapper();
            final var introspector = kind.equals("custom")
                ? new CachingClassIntrospector2() : new com.fasterxml.jackson.databind.introspect.BasicClassIntrospector();
            jackson2.setConfig(jackson2.getSerializationConfig().with(introspector));
            jackson2.setConfig(jackson2.getDeserializationConfig().with(introspector));
            mapper = jackson2;
        } else {
            final var custom = new tools.jackson.databind.introspect.BasicClassIntrospector() {
                private static final long serialVersionUID = 1L;
                @Override public tools.jackson.databind.introspect.BasicClassIntrospector forMapper() { return this; }
            };
            mapper = tools.jackson.databind.json.JsonMapper.builder().classIntrospector(kind.equals("custom")
                ? custom : new tools.jackson.databind.introspect.BasicClassIntrospector()).build();
        }
        if (kind.startsWith("null")) {
            final Object config = cacheField(mapper, kind.equals("nullSerialization") ? "_serializationConfig" : "_deserializationConfig");
            final Object owner = version == 2 ? cacheField(config, "_base") : config;
            Class<?> declaring = owner.getClass();
            while (declaring != null) {
                try {
                    final var field = declaring.getDeclaredField("_classIntrospector");
                    field.setAccessible(true);
                    field.set(owner, null);
                    break;
                } catch (final NoSuchFieldException missing) { declaring = declaring.getSuperclass(); }
            }
            assertNotNull(declaring, "fixture must null the configured introspector");
        }
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertEquals(kind.equals("defaults"), guard(context).allows(request(Other.class)), kind);
            assertEquals(kind.equals("defaults"), guard(context).allowsAfterRedefinition(request(Other.class)), kind);
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundEightJdkBeanRetainsOpenPropertySerializer(final int version) throws Exception {
        final Object mapper = mapper(version);
        final var event = new java.beans.PropertyChangeEvent("source", "bean", null, new ConverterInput());
        final String before = json(mapper, event);
        assertTrue(before.contains("\"newValue\":{\"value\":null}"), before);
        retainRootSerializers(mapper, version, java.beans.PropertyChangeEvent.class);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(ConverterInput.class)), "JDK bean retains runtime property codec");
            assertFalse(guard(context).allowsAfterRedefinition(request(ConverterInput.class)));
            assertFalse(guard(context).allows(request(Other.class)), "open JDK property cannot prove disjointness");
            assertEquals(before, json(mapper, event), "inspection is read-only");
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    @SuppressWarnings("deprecation")
    void roundEightModuleConverterRetainsEvictedOutput(final int version, final boolean nested) throws Exception {
        final Object mapper;
        if (version == 2) {
            final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
            module.addSerializer(ModuleValue.class, new com.fasterxml.jackson.databind.ser.std.StdDelegatingSerializer(
                new ModuleOutputConverter2()));
            mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        } else {
            final var module = new tools.jackson.databind.module.SimpleModule();
            module.addSerializer(ModuleValue.class, new tools.jackson.databind.ser.std.StdDelegatingSerializer(
                new ModuleOutputConverter3()));
            mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        }
        final Object value = nested ? new ModuleWrapper() : new ModuleValue();
        final String before = json(mapper, value);
        assertEquals(nested ? "{\"bean\":{\"value\":null}}" : "{\"value\":null}", before);
        retainRootSerializers(mapper, version, value.getClass());
        final int conversions = MODULE_CONVERSIONS.get();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(ConverterInput.class)), "module converter output survives eviction");
            assertFalse(guard(context).allowsAfterRedefinition(request(ConverterInput.class)));
            assertEquals(nested, guard(context).allows(request(Other.class)), "unresolved root delegate fails closed");
            assertEquals(conversions, MODULE_CONVERSIONS.get(), "inspection must not execute converters");
            assertEquals(before, json(mapper, value), "retained root still serializes converter output");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"objectMapper-2", "jsonMapper-2", "jsonMapper-3"})
    void moduleConverterRetainingWriterVetoes(final String scenario) throws Exception {
        moduleConverterRetainingWriterProbe(scenario, false);
    }

    @ParameterizedTest @ValueSource(strings = {"objectMapper-2", "jsonMapper-2", "jsonMapper-3"})
    void moduleConverterWithScalarOutputAndNoWriterStaysEligible(final String scenario) throws Exception {
        final Object mapper = stringConverterMapper(scenario, false);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final int conversions = MODULE_CONVERSIONS.get();
            assertTrue(guard(context).allows(request(PrebuiltComponent.class)));
            assertTrue(guard(context).allowsAfterRedefinition(request(PrebuiltComponent.class)));
            assertEquals(conversions, MODULE_CONVERSIONS.get(), "inspection must not execute converters");
            assertEquals("\"scalar\"", json(mapper, new ModuleValue()));
        }
    }

    @SuppressWarnings("deprecation")
    private static Object stringConverterMapper(final String scenario, final boolean retaining) {
        if (scenario.endsWith("2")) {
            final var module = new com.fasterxml.jackson.databind.module.SimpleModule();
            module.addSerializer(ModuleValue.class, new com.fasterxml.jackson.databind.ser.std.StdDelegatingSerializer(
                new RetainingStringConverter2(retaining)));
            return scenario.startsWith("objectMapper") ? new com.fasterxml.jackson.databind.ObjectMapper().registerModule(module)
                : com.fasterxml.jackson.databind.json.JsonMapper.builder().addModule(module).build();
        }
        final var module = new tools.jackson.databind.module.SimpleModule();
        module.addSerializer(ModuleValue.class, new tools.jackson.databind.ser.std.StdDelegatingSerializer(
            new RetainingStringConverter3(retaining)));
        return tools.jackson.databind.json.JsonMapper.builder().addModule(module).build();
    }

    static void moduleConverterRetainingWriterProbe(final String scenario, final boolean mutate) throws Exception {
        final int version = scenario.endsWith("2") ? 2 : 3;
        final Object mapper = stringConverterMapper(scenario, true);
        final String oldJson = "\"{\\\"value\\\":\\\"old\\\"}\"";
        assertEquals(oldJson, json(mapper, new ModuleValue()), "module serializer must invoke the retaining converter");
        mapper.getClass().getMethod("clearCaches").invoke(mapper);
        assertEquals(0, serializerCache(mapper).getClass().getMethod("size").invoke(serializerCache(mapper)));
        final byte[] changedBytes;
        try (var resource = PrebuiltComponent.class.getResourceAsStream("/"
            + PrebuiltComponent.class.getName().replace('.', '/') + ".class")) {
            final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
            final var output = new org.objectweb.asm.ClassWriter(reader, 0);
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, output) {
                @Override public void visitEnd() {
                    final var method = super.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "getAdded",
                        "()Ljava/lang/String;", null, null);
                    method.visitCode();
                    method.visitLdcInsn("new");
                    method.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
                    method.visitMaxs(1, 1);
                    method.visitEnd();
                    super.visitEnd();
                }
            }, 0);
            changedBytes = output.toByteArray();
        }
        final var original = request(PrebuiltComponent.class);
        final var previous = original.classChanges().getFirst().previousShape();
        final var current = ClassShapeReader.read(changedBytes);
        final var delta = ShapeComparator.compare(previous, current);
        assertTrue(delta.structural());
        final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(PrebuiltComponent.class.getName(), Path.of("PrebuiltComponent.java"),
                true, Optional.of(PrebuiltComponent.class), previous, current, delta)));
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final int conversions = MODULE_CONVERSIONS.get();
            final var policy = guard(context);
            final boolean before = policy.allows(change);
            if (mutate) {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(new java.lang.instrument.ClassDefinition(PrebuiltComponent.class, changedBytes));
            }
            final boolean after = policy.allowsAfterRedefinition(change);
            assertEquals(conversions, MODULE_CONVERSIONS.get(), "inspection must not execute converters");
            assertEquals(oldJson, json(mapper, new ModuleValue()), "converter retains the prefetched old component serializer");
            if (mutate) {
                final String fresh = json(mapper(version), new PrebuiltComponent());
                assertTrue(fresh.contains("\"added\":\"new\""), fresh);
            }
            assertAll(() -> assertFalse(before, "converter retains an opaque writer despite its String output"),
                () -> assertFalse(after, "post-check must veto the converter's retained writer"));
        }
    }

    @ParameterizedTest @CsvSource({"2,false", "3,false", "2,true", "3,true"})
    void roundNineIdentitySerializerRetainsEvictedId(final int version, final boolean after) throws Exception {
        roundNineProbe(version, after);
    }

    static void roundNineProbe(final int version, final boolean after) throws Exception {
        final Object mapper = mapper(version);
        final var value = new IdentityValue();
        final String before = json(mapper, value);
        assertEquals("{\"@id\":{\"value\":\"id\"},\"value\":\"bean\"}", before);
        retainRootSerializers(mapper, version, IdentityValue.class);
        final int generations = ID_GENERATIONS.get();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = guard(context);
            final var original = request(IdentityId.class);
            final byte[] changedBytes;
            try (var resource = IdentityId.class.getResourceAsStream("/" + IdentityId.class.getName().replace('.', '/') + ".class")) {
                final var reader = new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(resource).readAllBytes());
                final var writer = new org.objectweb.asm.ClassWriter(reader, 0);
                reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                    @Override public void visitEnd() {
                        super.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "added", "Ljava/lang/String;", null, null).visitEnd();
                        super.visitEnd();
                    }
                }, 0);
                changedBytes = writer.toByteArray();
            }
            final var previous = original.classChanges().getFirst().previousShape();
            final var current = ClassShapeReader.read(changedBytes);
            final var delta = ShapeComparator.compare(previous, current);
            assertTrue(delta.structural(), "ID edit adds a property");
            final var change = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, original.changedSourcePaths(), List.of(
                new EnhancedRedefinitionRequest.ClassChange(IdentityId.class.getName(), Path.of("IdentityId.java"), true,
                    Optional.of(IdentityId.class), previous, current, delta)));
            assertFalse(after ? policy.allowsAfterRedefinition(change) : policy.allows(change),
                "identity ID serializer survives nested cache eviction");
            assertTrue(policy.allows(request(Other.class)), "resolved final ID is disjoint from unrelated changes");
            assertEquals(generations, ID_GENERATIONS.get(), "inspection must not execute ID generators");
            assertEquals(before, json(mapper, value), "inspection is read-only");
        }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void roundNineIdentityDeserializerRetainsEvictedId(final int version) throws Exception {
        final Object mapper = mapper(version);
        final String input = "{\"@id\":{\"value\":\"id\"},\"value\":\"bean\"}";
        assertInstanceOf(IdentityValue.class, mapper.getClass().getMethod("readValue", String.class, Class.class)
            .invoke(mapper, input, IdentityValue.class));
        clearNestedDeserializers(mapper, version);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(IdentityId.class)));
            assertFalse(guard(context).allowsAfterRedefinition(request(IdentityId.class)));
            assertTrue(guard(context).allows(request(Other.class)), "resolved reader ID is disjoint");
        }
    }

    private static void retainRootSerializers(final Object mapper, final int version, final Class<?> root) throws Exception {
        final Object contexts = cacheField(mapper, version == 2 ? "_serializerProvider" : "_serializationContexts");
        final Object cache = cacheField(cacheField(contexts, version == 2 ? "_serializerCache" : "_cache"), "_sharedMap");
        final var retained = new java.util.HashMap<Object, Object>();
        cache.getClass().getMethod("contents", java.util.function.BiConsumer.class).invoke(cache,
            (java.util.function.BiConsumer<Object, Object>) (key, codec) -> {
                try {
                    final Object raw = cacheField(key, "_class");
                    final Object type = cacheField(key, "_type");
                    if (raw == root || type != null && type.getClass().getMethod("getRawClass").invoke(type) == root) {
                        retained.put(key, codec);
                    }
                } catch (final Exception failure) { throw new IllegalStateException(failure); }
            });
        assertFalse(retained.isEmpty(), "root serializer must really remain cached");
        cache.getClass().getMethod("clear").invoke(cache);
        for (final var entry : retained.entrySet()) {
            cache.getClass().getMethod("put", Object.class, Object.class).invoke(cache, entry.getKey(), entry.getValue());
        }
    }

    private static void clearNestedDeserializers(final Object mapper, final int version) throws Exception {
        final Object contexts = cacheField(mapper, version == 2 ? "_deserializationContext" : "_deserializationContexts");
        final Object cache = cacheField(cacheField(contexts, "_cache"), "_cachedDeserializers");
        cache.getClass().getMethod("clear").invoke(cache);
        assertEquals(1, ((java.util.Map<?, ?>) cacheField(mapper, "_rootDeserializers")).size());
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void defaultTypingFailsClosedEvenWithEmptyCaches(final int version) throws Exception {
        final Object mapper = version == 2 ? new com.fasterxml.jackson.databind.ObjectMapper().activateDefaultTyping(
            com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator.instance)
            : tools.jackson.databind.json.JsonMapper.builder().activateDefaultTyping(
                tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator.builder()
                    .allowIfSubType(Object.class).build()).build();
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void excessiveOrUnresolvablePropertyGraphFailsClosed(final boolean missing) throws Exception {
        final ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override protected Class<?> findClass(final String name) throws ClassNotFoundException {
                if (!name.startsWith("Graph")) { throw new ClassNotFoundException(name); }
                final int index = Integer.parseInt(name.substring(5));
                if (missing && index > 0) { throw new ClassNotFoundException(name); }
                final var writer = new org.objectweb.asm.ClassWriter(0);
                writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC,
                    name, null, "java/lang/Object", null);
                if (index < 2001) {
                    writer.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "bean", "LGraph" + (index + 1) + ";",
                        null, null).visitEnd();
                }
                writer.visitEnd();
                final byte[] bytes = writer.toByteArray();
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        final Class<?> root = loader.loadClass("Graph0");
        final var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.getSerializationConfig().findRootName(root);
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            assertFalse(guard(context).allows(request(Other.class)));
        }
    }

    @Test
    void postMutationChecksSurvivePolicyComposition() throws Exception {
        try (var context = new GenericApplicationContext()) {
            final Object mapper = mapper(2);
            context.getBeanFactory().registerSingleton("mapper", mapper);
            context.refresh();
            final var policy = EnhancedRedefinitionPolicy.anyOf(guard(context));
            final var request = request(Dto.class);
            assertTrue(policy.allowsAfterRedefinition(request));
            json(mapper, new Dto());
            assertFalse(policy.allowsAfterRedefinition(request));
        }
    }

    private static Object cacheField(final Object owner, final String name) throws Exception {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            try {
                final var field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (final NoSuchFieldException absent) { }
        }
        throw new NoSuchFieldException(name);
    }

    @ParameterizedTest @ValueSource(strings = {"class", "field", "method", "parameter"})
    void jacksonAnnotationValuesAreAlwaysStructural(final String location) {
        final byte[] previous = annotated(location, "old");
        final byte[] current = annotated(location, "new");
        assertTrue(ShapeComparator.compare(ClassShapeReader.read(previous), ClassShapeReader.read(current)).structural());
        assertEquals(ReloadTier.CONTEXT_REBUILD, new com.triumphinteractive.reload.core.ChangeClassifier().classify(
            new com.triumphinteractive.reload.core.ChangeSet(List.of(new com.triumphinteractive.reload.core.FileChange(
                Path.of("Sample.class"), com.triumphinteractive.reload.core.ChangeKind.MODIFIED, previous, current)))));
    }

    private static byte[] annotated(final String location, final String value) {
        final var writer = new org.objectweb.asm.ClassWriter(0);
        writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC,
            "Sample", null, "java/lang/Object", null);
        final var field = writer.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, "value", "I", null, null);
        final var method = writer.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "call", "(I)V", null, null);
        final String annotation = "Lcom/fasterxml/jackson/annotation/JsonProperty;";
        final var visitor = switch (location) {
            case "class" -> writer.visitAnnotation(annotation, true);
            case "field" -> field.visitAnnotation(annotation, true);
            case "method" -> method.visitAnnotation(annotation, true);
            case "parameter" -> method.visitParameterAnnotation(0, annotation, true);
            default -> throw new IllegalArgumentException(location);
        };
        visitor.visit("value", value);
        visitor.visitEnd();
        field.visitEnd();
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private void reload(final int version, final String scenario) throws Exception {
        reload(directory, version, scenario);
    }

    static void reload(final Path directory, final int version, final String scenario) throws Exception {
        final boolean customSerialization = scenario.equals("customSerialization");
        final boolean retainedSerialization = customSerialization || scenario.equals("serializerSnapshot");
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path source = root.resolve("LiveDto.java");
        final Path output = directory.resolve("classes");
        final String initial = "public class LiveDto { public String getValue() { return \"old\"; } }";
        Files.writeString(source, initial);
        try (var compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicReference<Object> servingMapper = new AtomicReference<>(customSerialization
            ? tools.jackson.databind.json.JsonMapper.builder().serializationContexts(new RetainingSerializationContexts3()).build()
            : mapper(version));
        final AtomicReference<Object> servingDto = new AtomicReference<>();
        final AtomicInteger accesses = new AtomicInteger();
        final AtomicInteger mutations = new AtomicInteger();
        final List<URLClassLoader> loaders = new java.util.ArrayList<>();
        final HttpServer server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try (var context = new GenericApplicationContext()) {
            final var loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null);
            loaders.add(loader);
            final Class<?> live = Class.forName("LiveDto", true, loader);
            servingDto.set(live.getConstructor().newInstance());
            context.getBeanFactory().registerSingleton("mapper", servingMapper.get());
            context.refresh();
            if (!scenario.equals("uncached") && !scenario.equals("window")) { json(servingMapper.get(), servingDto.get()); }
            if (retainedSerialization) { evictSharedSerializers(servingMapper.get(), servingDto.get(), customSerialization); }
            final var requestReady = new java.util.concurrent.CountDownLatch(1);
            final var requestDone = new java.util.concurrent.CountDownLatch(1);
            final AtomicReference<Throwable> requestFailure = new AtomicReference<>();
            final Thread requestThread = scenario.equals("window") ? Thread.ofPlatform().start(() -> {
                try {
                    assertTrue(requestReady.await(30, java.util.concurrent.TimeUnit.SECONDS));
                    assertEquals("{\"value\":\"old\"}", json(servingMapper.get(), servingDto.get()));
                } catch (final Throwable failure) { requestFailure.set(failure); }
                finally { requestDone.countDown(); }
            }) : null;
            server.createContext("/", exchange -> {
                try {
                    final byte[] bytes = json(servingMapper.get(), servingDto.get()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (final Exception failure) { throw new java.io.IOException(failure); }
                finally { exchange.close(); }
            });
            server.start();
            final var policy = JacksonEnhancedRedefinitionPolicy.guard(JacksonEnhancedRedefinitionPolicyTest.class.getClassLoader(), () -> {
                accesses.incrementAndGet();
                if (scenario.equals("body") || scenario.equals("failure")) {
                    throw new IllegalStateException("context inspection forbidden or failed");
                }
                return context;
            }, ignored -> true);
            final var config = new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10), loader)
                .withEnhancedRedefinitionPolicy(policy);
            final ContextRebuildHandler rebuilder = ignored -> {
                try {
                    final var replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null);
                    loaders.add(replacement);
                    servingDto.set(Class.forName("LiveDto", true, replacement).getConstructor().newInstance());
                    servingMapper.set(mapper(version));
                    return RebuildOutcome.success(Duration.ZERO, "fresh mapper and DTO");
                } catch (final Exception failure) { throw new IllegalStateException(failure); }
            };
            try (var engine = new ReloadEngine(config, new ReloadListener() {}, Optional.of(rebuilder), Optional.empty(),
                Optional.empty(), () -> true, replacements -> {
                    if (scenario.equals("window")) {
                        requestReady.countDown();
                        try {
                            assertTrue(requestDone.await(30, java.util.concurrent.TimeUnit.SECONDS));
                            if (requestFailure.get() != null) { throw new AssertionError(requestFailure.get()); }
                        } catch (final InterruptedException failure) { throw new IllegalStateException(failure); }
                    }
                    mutations.incrementAndGet();
                    return scenario.equals("body") || com.triumphinteractive.reload.agent.CapabilityDetector.detect()
                        .enhancedRedefinitionSupported() ? new RedefinitionService().redefine(replacements)
                        : RedefinitionResult.success(replacements.size(), Duration.ZERO);
                }, (name, ignored) -> Optional.ofNullable(name.equals("LiveDto") ? live : null),
                ReloadEngine.defaultFileOperations())) {
                Files.writeString(source, retainedSerialization ? initial.replace("public class LiveDto {",
                    "public class LiveDto { public String getAdded() { return \"new\"; }")
                    : scenario.equals("body") ? initial.replace("old", "new")
                    : initial.replace("public class LiveDto {", "public class LiveDto { public String added = \"new\";"));
                final ReloadOutcome result = engine.reloadNow(List.of(source));
                if (retainedSerialization) {
                    try (var client = HttpClient.newHttpClient()) {
                        final String body = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                            + server.getAddress().getPort() + "/")).build(), HttpResponse.BodyHandlers.ofString()).body();
                        assertAll(() -> assertTrue(result.applied(), result::detail),
                            () -> assertEquals(ReloadTier.CONTEXT_REBUILD, result.tier(), result::detail),
                            () -> assertEquals(0, mutations.get(), "retained serializer must veto before enhanced mutation"),
                            () -> assertTrue(body.contains("\"added\":\"new\""),
                                "applied=" + result.applied() + ", tier=" + result.tier() + ", JSON=" + body));
                    }
                    return;
                }
                assertTrue(result.applied(), result::detail);
                assertEquals(scenario.equals("body") ? ReloadTier.IN_PLACE : scenario.equals("uncached")
                    ? ReloadTier.IN_PLACE_ENHANCED : ReloadTier.CONTEXT_REBUILD, result.tier(), result::detail);
                assertEquals(scenario.equals("body") || scenario.equals("uncached") || scenario.equals("window") ? 1 : 0, mutations.get());
                assertEquals(scenario.equals("body") ? 0 : scenario.equals("uncached") || scenario.equals("window") ? 2 : 1, accesses.get());
                if (requestThread != null) { requestThread.join(30000); assertFalse(requestThread.isAlive()); }
                if (!scenario.equals("uncached")) {
                    try (var client = HttpClient.newHttpClient()) {
                        final String body = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                            + server.getAddress().getPort() + "/")).build(), HttpResponse.BodyHandlers.ofString()).body();
                        assertTrue(body.contains(scenario.equals("body") ? "\"value\":\"new\"" : "\"added\":\"new\""), body);
                    }
                }
            }
        } finally {
            server.stop(0);
            for (final var loader : loaders) { loader.close(); }
        }
    }
}
