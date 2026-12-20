package com.triumphinteractive.reload.engine;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import com.triumphinteractive.reload.agent.InstrumentationHolder;

/** Read-only, fail-closed Jackson cache veto before and after enhanced JVM mutation. */
public final class JacksonEnhancedRedefinitionPolicy {
    private static final String JACKSON_2 = "com.fasterxml.jackson.databind.ObjectMapper";
    private static final String JACKSON_3 = "tools.jackson.databind.ObjectMapper";
    private static final String SHARED = "tools.jackson.databind.json.JsonMapper$SharedWrapper";

    // Exact ser/deser class inventory from databind 2.21.5 and 3.1.5. Package membership is not trust.
    private static final Set<String> CODEC_TYPES_2 = Set.of("""
        deser.AbstractDeserializer deser.BasicDeserializerFactory deser.BasicDeserializerFactory$ContainerDefaultMappings
        deser.BeanDeserializer deser.BeanDeserializer$1 deser.BeanDeserializer$BeanReferring deser.BeanDeserializerBase
        deser.BeanDeserializerBuilder deser.BeanDeserializerFactory deser.BeanDeserializerModifier
        deser.BuilderBasedDeserializer deser.BuilderBasedDeserializer$1 deser.ContextualDeserializer deser.ContextualKeyDeserializer
        deser.CreatorProperty deser.DataFormatReaders deser.DataFormatReaders$AccessorForReader deser.DataFormatReaders$Match
        deser.DefaultDeserializationContext deser.DefaultDeserializationContext$Impl deser.DeserializationProblemHandler
        deser.DeserializerCache deser.DeserializerFactory deser.Deserializers deser.Deserializers$Base deser.KeyDeserializers
        deser.NullValueProvider deser.ResolvableDeserializer deser.SettableAnyProperty deser.SettableAnyProperty$AnySetterReferring
        deser.SettableAnyProperty$JsonNodeFieldAnyProperty deser.SettableAnyProperty$JsonNodeParameterAnyProperty
        deser.SettableAnyProperty$MapFieldAnyProperty deser.SettableAnyProperty$MapParameterAnyProperty
        deser.SettableAnyProperty$MethodAnyProperty deser.SettableBeanProperty deser.SettableBeanProperty$Delegating
        deser.UnresolvedForwardReference deser.UnresolvedId deser.ValueInstantiator deser.ValueInstantiator$Base
        deser.ValueInstantiator$Delegating deser.ValueInstantiator$Gettable deser.ValueInstantiators deser.ValueInstantiators$Base
        deser.impl.BeanAsArrayBuilderDeserializer deser.impl.BeanAsArrayDeserializer deser.impl.BeanPropertyMap
        deser.impl.CreatorCandidate deser.impl.CreatorCandidate$Param deser.impl.CreatorCollector deser.impl.ErrorThrowingDeserializer
        deser.impl.ExternalTypeHandler deser.impl.ExternalTypeHandler$Builder deser.impl.ExternalTypeHandler$ExtTypedProperty
        deser.impl.FailingDeserializer deser.impl.FieldProperty deser.impl.InnerClassProperty deser.impl.JDKValueInstantiators
        deser.impl.JDKValueInstantiators$ArrayListInstantiator deser.impl.JDKValueInstantiators$ConcurrentHashMapInstantiator
        deser.impl.JDKValueInstantiators$ConstantValueInstantiator deser.impl.JDKValueInstantiators$HashMapInstantiator
        deser.impl.JDKValueInstantiators$HashSetInstantiator deser.impl.JDKValueInstantiators$JDKValueInstantiator
        deser.impl.JDKValueInstantiators$LinkedHashMapInstantiator deser.impl.JDKValueInstantiators$LinkedHashSetInstantiator
        deser.impl.JDKValueInstantiators$LinkedListInstantiator deser.impl.JDKValueInstantiators$PropertiesInstantiator
        deser.impl.JDKValueInstantiators$TreeMapInstantiator deser.impl.JDKValueInstantiators$TreeSetInstantiator
        deser.impl.JavaUtilCollectionsDeserializers deser.impl.JavaUtilCollectionsDeserializers$JavaUtilCollectionsConverter
        deser.impl.ManagedReferenceProperty deser.impl.MergingSettableBeanProperty deser.impl.MethodProperty
        deser.impl.NullsAsEmptyProvider deser.impl.NullsConstantProvider deser.impl.NullsFailProvider deser.impl.ObjectIdReader
        deser.impl.ObjectIdReferenceProperty deser.impl.ObjectIdReferenceProperty$PropertyReferring deser.impl.ObjectIdValueProperty
        deser.impl.PropertyBasedCreator deser.impl.PropertyBasedCreator$CaseInsensitiveMap deser.impl.PropertyBasedObjectIdGenerator
        deser.impl.PropertyValue deser.impl.PropertyValue$Any deser.impl.PropertyValue$AnyParameter deser.impl.PropertyValue$Map
        deser.impl.PropertyValue$Merging deser.impl.PropertyValue$Regular deser.impl.PropertyValueBuffer
        deser.impl.ReadableObjectId deser.impl.ReadableObjectId$Referring deser.impl.SetterlessProperty
        deser.impl.TypeWrappedDeserializer deser.impl.UnsupportedTypeDeserializer deser.impl.UnwrappedPropertyHandler deser.impl.ValueInjector
        deser.std.ArrayBlockingQueueDeserializer deser.std.AtomicBooleanDeserializer deser.std.AtomicIntegerDeserializer
        deser.std.AtomicLongDeserializer deser.std.AtomicReferenceDeserializer deser.std.BaseNodeDeserializer
        deser.std.BaseNodeDeserializer$ContainerStack deser.std.ByteBufferDeserializer deser.std.CollectionDeserializer
        deser.std.CollectionDeserializer$CollectionReferring deser.std.CollectionDeserializer$CollectionReferringAccumulator
        deser.std.ContainerDeserializerBase deser.std.DateDeserializers deser.std.DateDeserializers$1
        deser.std.DateDeserializers$CalendarDeserializer deser.std.DateDeserializers$DateBasedDeserializer
        deser.std.DateDeserializers$DateDeserializer deser.std.DateDeserializers$SqlDateDeserializer
        deser.std.DateDeserializers$TimestampDeserializer deser.std.DelegatingDeserializer deser.std.EnumDeserializer
        deser.std.EnumDeserializer$1 deser.std.EnumMapDeserializer deser.std.EnumSetDeserializer deser.std.FactoryBasedEnumDeserializer
        deser.std.FromStringDeserializer deser.std.FromStringDeserializer$Std deser.std.FromStringDeserializer$StringBufferDeserializer
        deser.std.FromStringDeserializer$StringBuilderDeserializer deser.std.InetAddressValidator deser.std.JdkDeserializers
        deser.std.JsonLocationInstantiator deser.std.JsonNodeDeserializer deser.std.JsonNodeDeserializer$ArrayDeserializer
        deser.std.JsonNodeDeserializer$ObjectDeserializer deser.std.MapDeserializer deser.std.MapDeserializer$MapReferring
        deser.std.MapDeserializer$MapReferringAccumulator deser.std.MapEntryDeserializer deser.std.NullifyingDeserializer
        deser.std.NumberDeserializers deser.std.NumberDeserializers$1 deser.std.NumberDeserializers$BigDecimalDeserializer
        deser.std.NumberDeserializers$BigIntegerDeserializer deser.std.NumberDeserializers$BooleanDeserializer
        deser.std.NumberDeserializers$ByteDeserializer deser.std.NumberDeserializers$CharacterDeserializer
        deser.std.NumberDeserializers$DoubleDeserializer deser.std.NumberDeserializers$FloatDeserializer
        deser.std.NumberDeserializers$IntegerDeserializer deser.std.NumberDeserializers$LongDeserializer
        deser.std.NumberDeserializers$NumberDeserializer deser.std.NumberDeserializers$PrimitiveOrWrapperDeserializer
        deser.std.NumberDeserializers$ShortDeserializer deser.std.ObjectArrayDeserializer deser.std.ObjectArrayDeserializer$ArrayReferring
        deser.std.ObjectArrayDeserializer$ObjectArrayReferringAccumulator deser.std.PrimitiveArrayDeserializers
        deser.std.PrimitiveArrayDeserializers$BooleanDeser deser.std.PrimitiveArrayDeserializers$ByteDeser
        deser.std.PrimitiveArrayDeserializers$CharDeser deser.std.PrimitiveArrayDeserializers$DoubleDeser
        deser.std.PrimitiveArrayDeserializers$FloatDeser deser.std.PrimitiveArrayDeserializers$IntDeser
        deser.std.PrimitiveArrayDeserializers$LongDeser deser.std.PrimitiveArrayDeserializers$ShortDeser
        deser.std.ReferenceTypeDeserializer deser.std.StackTraceElementDeserializer deser.std.StackTraceElementDeserializer$Adapter
        deser.std.StdDelegatingDeserializer deser.std.StdDeserializer deser.std.StdDeserializer$1 deser.std.StdKeyDeserializer
        deser.std.StdKeyDeserializer$DelegatingKD deser.std.StdKeyDeserializer$EnumKD deser.std.StdKeyDeserializer$StringCtorKeyDeserializer
        deser.std.StdKeyDeserializer$StringFactoryKeyDeserializer deser.std.StdKeyDeserializer$StringKD deser.std.StdKeyDeserializers
        deser.std.StdNodeBasedDeserializer deser.std.StdScalarDeserializer deser.std.StdValueInstantiator
        deser.std.StringArrayDeserializer deser.std.StringCollectionDeserializer deser.std.StringDeserializer
        deser.std.ThreadGroupDeserializer deser.std.ThrowableDeserializer deser.std.TokenBufferDeserializer deser.std.UUIDDeserializer
        deser.std.UntypedObjectDeserializer deser.std.UntypedObjectDeserializerNR deser.std.UntypedObjectDeserializerNR$Scope
        ser.AnyGetterWriter ser.BasicSerializerFactory ser.BasicSerializerFactory$1 ser.BeanPropertyFilter ser.BeanPropertyWriter
        ser.BeanSerializer ser.BeanSerializerBuilder ser.BeanSerializerFactory ser.BeanSerializerModifier ser.ContainerSerializer
        ser.ContextualSerializer ser.DefaultSerializerProvider ser.DefaultSerializerProvider$Impl ser.FilterProvider
        ser.PropertyBuilder ser.PropertyBuilder$1 ser.PropertyFilter ser.PropertyWriter ser.ResolvableSerializer ser.SerializerCache
        ser.SerializerFactory ser.Serializers ser.Serializers$Base ser.VirtualBeanPropertyWriter ser.impl.AttributePropertyWriter
        ser.impl.BeanAsArraySerializer ser.impl.FailingSerializer ser.impl.FilteredBeanPropertyWriter
        ser.impl.FilteredBeanPropertyWriter$MultiView ser.impl.FilteredBeanPropertyWriter$SingleView ser.impl.IndexedListSerializer
        ser.impl.IndexedStringListSerializer ser.impl.IteratorSerializer ser.impl.MapEntryAsPOJOSerializer
        ser.impl.MapEntrySerializer ser.impl.MapEntrySerializer$1 ser.impl.ObjectIdWriter ser.impl.PropertyBasedObjectIdGenerator
        ser.impl.PropertySerializerMap ser.impl.PropertySerializerMap$Double ser.impl.PropertySerializerMap$Empty
        ser.impl.PropertySerializerMap$Multi ser.impl.PropertySerializerMap$SerializerAndMapResult ser.impl.PropertySerializerMap$Single
        ser.impl.PropertySerializerMap$TypeAndSerializer ser.impl.ReadOnlyClassToSerializerMap ser.impl.ReadOnlyClassToSerializerMap$Bucket
        ser.impl.SimpleBeanPropertyFilter ser.impl.SimpleBeanPropertyFilter$1 ser.impl.SimpleBeanPropertyFilter$FilterExceptFilter
        ser.impl.SimpleBeanPropertyFilter$SerializeExceptFilter ser.impl.SimpleFilterProvider ser.impl.StringArraySerializer
        ser.impl.StringCollectionSerializer ser.impl.TypeWrappedSerializer ser.impl.UnknownSerializer ser.impl.UnsupportedTypeSerializer
        ser.impl.UnwrappingBeanPropertyWriter ser.impl.UnwrappingBeanPropertyWriter$1 ser.impl.UnwrappingBeanSerializer ser.impl.WritableObjectId
        ser.std.ArraySerializerBase ser.std.AsArraySerializerBase ser.std.AtomicReferenceSerializer
        ser.std.BeanSerializerBase ser.std.BeanSerializerBase$1 ser.std.BooleanSerializer ser.std.BooleanSerializer$AsNumber
        ser.std.ByteArraySerializer ser.std.ByteBufferSerializer ser.std.CalendarSerializer ser.std.ClassSerializer
        ser.std.CollectionSerializer ser.std.DateSerializer ser.std.DateTimeSerializerBase ser.std.EnumSerializer
        ser.std.EnumSetSerializer ser.std.FileSerializer ser.std.InetAddressSerializer ser.std.InetSocketAddressSerializer
        ser.std.IterableSerializer ser.std.JsonValueSerializer ser.std.JsonValueSerializer$TypeSerializerRerouter ser.std.MapProperty
        ser.std.MapSerializer ser.std.MapSerializer$1 ser.std.NonTypedScalarSerializerBase ser.std.NullSerializer
        ser.std.NumberSerializer ser.std.NumberSerializer$1 ser.std.NumberSerializer$BigDecimalAsStringSerializer
        ser.std.NumberSerializers ser.std.NumberSerializers$1 ser.std.NumberSerializers$Base ser.std.NumberSerializers$DoubleSerializer
        ser.std.NumberSerializers$FloatSerializer ser.std.NumberSerializers$IntLikeSerializer ser.std.NumberSerializers$IntegerSerializer
        ser.std.NumberSerializers$LongSerializer ser.std.NumberSerializers$ShortSerializer ser.std.ObjectArraySerializer
        ser.std.RawSerializer ser.std.ReferenceTypeSerializer ser.std.ReferenceTypeSerializer$1 ser.std.SerializableSerializer
        ser.std.SqlDateSerializer ser.std.SqlTimeSerializer ser.std.StaticListSerializerBase ser.std.StdArraySerializers
        ser.std.StdArraySerializers$1 ser.std.StdArraySerializers$BinaryDoubleArraySerializer
        ser.std.StdArraySerializers$BinaryFloatArraySerializer ser.std.StdArraySerializers$BooleanArraySerializer
        ser.std.StdArraySerializers$CharArraySerializer ser.std.StdArraySerializers$DoubleArraySerializer
        ser.std.StdArraySerializers$FloatArraySerializer ser.std.StdArraySerializers$IntArraySerializer
        ser.std.StdArraySerializers$LongArraySerializer ser.std.StdArraySerializers$ShortArraySerializer
        ser.std.StdArraySerializers$TypedPrimitiveArraySerializer ser.std.StdDelegatingSerializer ser.std.StdJdkSerializers
        ser.std.StdJdkSerializers$AtomicBooleanSerializer ser.std.StdJdkSerializers$AtomicIntegerSerializer
        ser.std.StdJdkSerializers$AtomicLongSerializer ser.std.StdKeySerializer ser.std.StdKeySerializers
        ser.std.StdKeySerializers$Default ser.std.StdKeySerializers$Dynamic ser.std.StdKeySerializers$EnumKeySerializer
        ser.std.StdKeySerializers$StringKeySerializer ser.std.StdScalarSerializer ser.std.StdSerializer ser.std.StringSerializer
        ser.std.TimeZoneSerializer ser.std.ToEmptyObjectSerializer ser.std.ToStringSerializer ser.std.ToStringSerializerBase
        ser.std.TokenBufferSerializer ser.std.UUIDSerializer
        """.strip().split("\\s+"));
    private static final Set<String> CODEC_TYPES_3 = Set.of("""
        deser.AbstractDeserializer deser.BasicDeserializerFactory deser.BasicDeserializerFactory$ContainerDefaultMappings
        deser.BeanDeserializerBuilder deser.BeanDeserializerFactory deser.CollectingProblemHandler deser.ContextualKeyDeserializer
        deser.CreatorProperty deser.DeserializationContextExt deser.DeserializationContextExt$Impl deser.DeserializationProblemHandler
        deser.DeserializerCache deser.DeserializerFactory deser.Deserializers deser.Deserializers$Base deser.KeyDeserializers
        deser.NullValueProvider deser.ReadableObjectId deser.ReadableObjectId$Referring deser.SettableAnyProperty
        deser.SettableAnyProperty$AnySetterReferring deser.SettableAnyProperty$JsonNodeFieldAnyProperty
        deser.SettableAnyProperty$JsonNodeParameterAnyProperty deser.SettableAnyProperty$MapFieldAnyProperty
        deser.SettableAnyProperty$MapParameterAnyProperty deser.SettableAnyProperty$MethodAnyProperty
        deser.SettableBeanProperty deser.SettableBeanProperty$Delegating deser.UnresolvedForwardReference deser.UnresolvedId
        deser.ValueDeserializerModifier deser.ValueInstantiator deser.ValueInstantiator$Base deser.ValueInstantiator$Delegating
        deser.ValueInstantiator$Gettable deser.ValueInstantiators deser.ValueInstantiators$Base
        deser.bean.BeanAsArrayBuilderDeserializer deser.bean.BeanAsArrayDeserializer deser.bean.BeanDeserializer
        deser.bean.BeanDeserializer$1 deser.bean.BeanDeserializer$BeanReferring deser.bean.BeanDeserializerBase
        deser.bean.BeanPropertyMap deser.bean.BuilderBasedDeserializer deser.bean.BuilderBasedDeserializer$1
        deser.bean.CreatorCandidate deser.bean.CreatorCandidate$Param deser.bean.CreatorCollector
        deser.bean.PropertyBasedCreator deser.bean.PropertyBasedCreator$CaseInsensitiveMap deser.bean.PropertyValue
        deser.bean.PropertyValue$Any deser.bean.PropertyValue$AnyParameter deser.bean.PropertyValue$Map
        deser.bean.PropertyValue$Merging deser.bean.PropertyValue$Regular deser.bean.PropertyValueBuffer
        deser.impl.ErrorThrowingDeserializer deser.impl.ExternalTypeHandler deser.impl.ExternalTypeHandler$Builder
        deser.impl.ExternalTypeHandler$ExtTypedProperty deser.impl.FailingDeserializer deser.impl.InnerClassProperty
        deser.impl.ManagedReferenceProperty deser.impl.MergingSettableBeanProperty deser.impl.MethodProperty
        deser.impl.MethodProperty$SetterHolder deser.impl.NullsAsEmptyProvider deser.impl.NullsConstantProvider
        deser.impl.NullsFailProvider deser.impl.ObjectIdReader deser.impl.ObjectIdReferenceProperty
        deser.impl.ObjectIdReferenceProperty$PropertyReferring deser.impl.ObjectIdValueProperty
        deser.impl.PropertyBasedObjectIdGenerator deser.impl.SetterlessProperty deser.impl.TypeWrappedDeserializer
        deser.impl.UnsupportedTypeDeserializer deser.impl.UnwrappedPropertyHandler deser.impl.ValueInjector
        deser.jackson.BaseNodeDeserializer deser.jackson.BaseNodeDeserializer$ContainerStack deser.jackson.JsonNodeDeserializer
        deser.jackson.JsonNodeDeserializer$ArrayDeserializer deser.jackson.JsonNodeDeserializer$ObjectDeserializer
        deser.jackson.TokenBufferDeserializer deser.jackson.TokenStreamLocationInstantiator
        deser.jdk.ArrayBlockingQueueDeserializer deser.jdk.AtomicBooleanDeserializer deser.jdk.AtomicIntegerDeserializer
        deser.jdk.AtomicLongDeserializer deser.jdk.AtomicReferenceDeserializer deser.jdk.ByteBufferDeserializer
        deser.jdk.CollectionDeserializer deser.jdk.CollectionDeserializer$CollectionReferring
        deser.jdk.CollectionDeserializer$CollectionReferringAccumulator deser.jdk.DateBasedDeserializer deser.jdk.DateBasedDeserializer$1
        deser.jdk.EnumDeserializer deser.jdk.EnumDeserializer$1 deser.jdk.EnumMapDeserializer deser.jdk.EnumSetDeserializer
        deser.jdk.FactoryBasedEnumDeserializer deser.jdk.InetAddressValidator deser.jdk.JDKDateDeserializers
        deser.jdk.JDKFromStringDeserializer deser.jdk.JDKFromStringDeserializer$NioPathDeserializer
        deser.jdk.JDKFromStringDeserializer$NioPathDeserializer$NioPathWindowsChecker
        deser.jdk.JDKFromStringDeserializer$NioPathHelper
        deser.jdk.JDKFromStringDeserializer$NioPathHelper$NioPathWindowsChecker
        deser.jdk.JDKFromStringDeserializer$StringBufferDeserializer deser.jdk.JDKFromStringDeserializer$StringBuilderDeserializer
        deser.jdk.JDKKeyDeserializer deser.jdk.JDKKeyDeserializer$DelegatingKD deser.jdk.JDKKeyDeserializer$EnumKD
        deser.jdk.JDKKeyDeserializer$StringCtorKeyDeserializer deser.jdk.JDKKeyDeserializer$StringFactoryKeyDeserializer
        deser.jdk.JDKKeyDeserializer$StringKD deser.jdk.JDKKeyDeserializers deser.jdk.JDKMiscDeserializers
        deser.jdk.JDKValueInstantiators deser.jdk.JDKValueInstantiators$ArrayListInstantiator
        deser.jdk.JDKValueInstantiators$ConcurrentHashMapInstantiator deser.jdk.JDKValueInstantiators$ConstantValueInstantiator
        deser.jdk.JDKValueInstantiators$HashMapInstantiator deser.jdk.JDKValueInstantiators$HashSetInstantiator
        deser.jdk.JDKValueInstantiators$JDKValueInstantiator deser.jdk.JDKValueInstantiators$LinkedHashMapInstantiator
        deser.jdk.JDKValueInstantiators$LinkedHashSetInstantiator deser.jdk.JDKValueInstantiators$LinkedListInstantiator
        deser.jdk.JDKValueInstantiators$PropertiesInstantiator deser.jdk.JDKValueInstantiators$TreeMapInstantiator
        deser.jdk.JDKValueInstantiators$TreeSetInstantiator deser.jdk.JavaUtilCalendarDeserializer
        deser.jdk.JavaUtilCollectionsDeserializers deser.jdk.JavaUtilCollectionsDeserializers$JavaUtilCollectionsConverter
        deser.jdk.JavaUtilDateDeserializer deser.jdk.MapDeserializer deser.jdk.MapDeserializer$MapReferring
        deser.jdk.MapDeserializer$MapReferringAccumulator deser.jdk.MapEntryDeserializer deser.jdk.MapEntryDeserializer$1
        deser.jdk.MapEntryDeserializer$POJOWrappedDeserializer deser.jdk.NullKeySkippable deser.jdk.NumberDeserializers
        deser.jdk.NumberDeserializers$1 deser.jdk.NumberDeserializers$BigDecimalDeserializer
        deser.jdk.NumberDeserializers$BigIntegerDeserializer deser.jdk.NumberDeserializers$BooleanDeserializer
        deser.jdk.NumberDeserializers$ByteDeserializer deser.jdk.NumberDeserializers$CharacterDeserializer
        deser.jdk.NumberDeserializers$DoubleDeserializer deser.jdk.NumberDeserializers$FloatDeserializer
        deser.jdk.NumberDeserializers$IntegerDeserializer deser.jdk.NumberDeserializers$LongDeserializer
        deser.jdk.NumberDeserializers$NumberDeserializer deser.jdk.NumberDeserializers$PrimitiveOrWrapperDeserializer
        deser.jdk.NumberDeserializers$ShortDeserializer deser.jdk.ObjectArrayDeserializer deser.jdk.ObjectArrayDeserializer$ArrayReferring
        deser.jdk.ObjectArrayDeserializer$ObjectArrayReferringAccumulator deser.jdk.PatternDeserializer deser.jdk.PrimitiveArrayDeserializers
        deser.jdk.PrimitiveArrayDeserializers$BooleanDeser deser.jdk.PrimitiveArrayDeserializers$ByteDeser
        deser.jdk.PrimitiveArrayDeserializers$CharDeser deser.jdk.PrimitiveArrayDeserializers$DoubleDeser
        deser.jdk.PrimitiveArrayDeserializers$FloatDeser deser.jdk.PrimitiveArrayDeserializers$IntDeser
        deser.jdk.PrimitiveArrayDeserializers$LongDeser deser.jdk.PrimitiveArrayDeserializers$ShortDeser
        deser.jdk.RadixDeserializerFactory deser.jdk.StackTraceElementDeserializer deser.jdk.StackTraceElementDeserializer$Adapter
        deser.jdk.StringArrayDeserializer deser.jdk.StringCollectionDeserializer deser.jdk.StringDeserializer
        deser.jdk.ThreadGroupDeserializer deser.jdk.ThrowableDeserializer deser.jdk.ThrowableDeserializer$StdPropNames deser.jdk.UUIDDeserializer
        deser.jdk.UntypedObjectDeserializer deser.jdk.UntypedObjectDeserializerNR deser.jdk.UntypedObjectDeserializerNR$Scope
        deser.std.ContainerDeserializerBase deser.std.DelegatingDeserializer deser.std.FromStringDeserializer
        deser.std.FromStringWithRadixToNumberDeserializer deser.std.FunctionalScalarDeserializer deser.std.NullifyingDeserializer
        deser.std.ReferenceTypeDeserializer deser.std.StdConvertingDeserializer deser.std.StdDeserializer deser.std.StdDeserializer$1
        deser.std.StdNodeBasedDeserializer deser.std.StdScalarDeserializer deser.std.StdValueInstantiator
        ser.AnyGetterWriter ser.BasicSerializerFactory ser.BasicSerializerFactory$1 ser.BeanPropertyWriter ser.BeanPropertyWriter$GetterHolder
        ser.BeanSerializer ser.BeanSerializerBuilder ser.BeanSerializerFactory ser.FilterProvider ser.PropertyBuilder
        ser.PropertyBuilder$1 ser.PropertyFilter ser.PropertyWriter ser.SerializationContextExt ser.SerializationContextExt$Impl
        ser.SerializerCache ser.SerializerFactory ser.Serializers ser.Serializers$Base ser.UnrolledBeanSerializer
        ser.ValueSerializerModifier ser.VirtualBeanPropertyWriter ser.WritableObjectId ser.bean.BeanAsArraySerializer
        ser.bean.BeanSerializerBase ser.bean.BeanSerializerBase$1 ser.bean.UnrolledBeanAsArraySerializer
        ser.bean.UnwrappingBeanPropertyWriter ser.bean.UnwrappingBeanPropertyWriter$1 ser.bean.UnwrappingBeanSerializer
        ser.impl.AttributePropertyWriter ser.impl.FailingSerializer ser.impl.FilteredBeanPropertyWriter
        ser.impl.FilteredBeanPropertyWriter$MultiView ser.impl.FilteredBeanPropertyWriter$SingleView ser.impl.ObjectIdWriter
        ser.impl.PropertyBasedObjectIdGenerator ser.impl.PropertySerializerMap ser.impl.PropertySerializerMap$Double
        ser.impl.PropertySerializerMap$Empty ser.impl.PropertySerializerMap$Multi ser.impl.PropertySerializerMap$SerializerAndMapResult
        ser.impl.PropertySerializerMap$Single ser.impl.PropertySerializerMap$TypeAndSerializer
        ser.impl.ReadOnlyClassToSerializerMap ser.impl.ReadOnlyClassToSerializerMap$Bucket ser.impl.TypeWrappedSerializer
        ser.impl.UnknownSerializer ser.impl.UnsupportedTypeSerializer ser.jackson.JacksonSerializableSerializer
        ser.jackson.JsonValueSerializer ser.jackson.JsonValueSerializer$JsonValueProperty ser.jackson.JsonValueSerializer$TypeSerializerRerouter ser.jackson.RawSerializer
        ser.jackson.TokenBufferSerializer ser.jdk.AtomicReferenceSerializer ser.jdk.BooleanSerializer ser.jdk.BooleanSerializer$AsNumber
        ser.jdk.ByteArraySerializer ser.jdk.ByteBufferSerializer ser.jdk.CollectionSerializer ser.jdk.DateTimeSerializerBase
        ser.jdk.EnumSerializer ser.jdk.EnumSetSerializer ser.jdk.IndexedListSerializer ser.jdk.IndexedStringListSerializer
        ser.jdk.InetAddressSerializer ser.jdk.InetSocketAddressSerializer ser.jdk.IterableSerializer ser.jdk.IteratorSerializer
        ser.jdk.JDKArraySerializers ser.jdk.JDKArraySerializers$1 ser.jdk.JDKArraySerializers$BinaryDoubleArraySerializer
        ser.jdk.JDKArraySerializers$BinaryFloatArraySerializer ser.jdk.JDKArraySerializers$BooleanArraySerializer
        ser.jdk.JDKArraySerializers$CharArraySerializer ser.jdk.JDKArraySerializers$DoubleArraySerializer
        ser.jdk.JDKArraySerializers$FloatArraySerializer ser.jdk.JDKArraySerializers$IntArraySerializer
        ser.jdk.JDKArraySerializers$LongArraySerializer ser.jdk.JDKArraySerializers$ShortArraySerializer
        ser.jdk.JDKArraySerializers$TypedPrimitiveArraySerializer ser.jdk.JDKCoreSerializers ser.jdk.JDKKeySerializers
        ser.jdk.JDKKeySerializers$Default ser.jdk.JDKKeySerializers$Dynamic ser.jdk.JDKKeySerializers$EnumKeySerializer
        ser.jdk.JDKKeySerializers$StringKeySerializer ser.jdk.JDKMiscSerializers ser.jdk.JDKMiscSerializers$AtomicBooleanSerializer
        ser.jdk.JDKMiscSerializers$AtomicIntegerSerializer ser.jdk.JDKMiscSerializers$AtomicLongSerializer
        ser.jdk.JDKMiscSerializers$ByteArrayOutputStreamSerializer ser.jdk.JDKStringLikeSerializer
        ser.jdk.JavaUtilCalendarSerializer ser.jdk.JavaUtilDateSerializer ser.jdk.MapEntryAsPOJOSerializer
        ser.jdk.MapEntrySerializer ser.jdk.MapEntrySerializer$1 ser.jdk.MapProperty ser.jdk.MapSerializer ser.jdk.MapSerializer$1
        ser.jdk.MapSerializer$ChainedMapProperty
        ser.jdk.NumberSerializer ser.jdk.NumberSerializer$1 ser.jdk.NumberSerializer$BigDecimalAsStringSerializer
        ser.jdk.NumberSerializers ser.jdk.NumberSerializers$1 ser.jdk.NumberSerializers$Base ser.jdk.NumberSerializers$DoubleSerializer
        ser.jdk.NumberSerializers$FloatSerializer ser.jdk.NumberSerializers$IntLikeSerializer ser.jdk.NumberSerializers$IntegerSerializer
        ser.jdk.NumberSerializers$LongSerializer ser.jdk.NumberSerializers$ShortSerializer ser.jdk.NumberToStringWithRadixSerializer
        ser.jdk.ObjectArraySerializer ser.jdk.ObjectArraySerializer$1 ser.jdk.ObjectArraySerializer$TypeIdCheck
        ser.jdk.StaticListSerializerBase ser.jdk.StaticListSerializerBase$1
        ser.jdk.StringArraySerializer ser.jdk.StringArraySerializer$1 ser.jdk.StringCollectionSerializer ser.jdk.StringSerializer
        ser.jdk.TimeZoneSerializer ser.jdk.UUIDSerializer ser.std.ArraySerializerBase ser.std.ArraySerializerBase$1
        ser.std.AsArraySerializerBase ser.std.AsArraySerializerBase$1 ser.std.DelegatingSerializer ser.std.NullSerializer
        ser.std.ReferenceTypeSerializer ser.std.ReferenceTypeSerializer$1 ser.std.SimpleBeanPropertyFilter
        ser.std.SimpleBeanPropertyFilter$FilterExceptFilter ser.std.SimpleBeanPropertyFilter$SerializeExceptFilter
        ser.std.SimpleFilterProvider ser.std.StdContainerSerializer ser.std.StdConvertingSerializer ser.std.StdDelegatingSerializer
        ser.std.StdDynamicSerializer ser.std.StdScalarSerializer ser.std.StdSerializer ser.std.ToEmptyObjectSerializer
        ser.std.ToStringSerializer ser.std.ToStringSerializerBase
        """.strip().split("\\s+"));

    private JacksonEnhancedRedefinitionPolicy() { }

    /** Returns the original policy when databind is absent. Never initializes Jackson classes. */
    public static EnhancedRedefinitionPolicy guard(final ClassLoader loader, final Supplier<?> context,
        final EnhancedRedefinitionPolicy approval) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(approval, "approval");
        try {
            if (load(JACKSON_2, loader) == null && load(JACKSON_3, loader) == null) {
                return approval;
            }
        } catch (final LinkageError | RuntimeException failure) {
            return EnhancedRedefinitionPolicy.denyAll();
        }
        return new EnhancedRedefinitionPolicy() {
            @Override public boolean allows(final EnhancedRedefinitionRequest request) {
                return approval.allows(request) && inspect(request);
            }

            @Override public boolean allowsAfterRedefinition(final EnhancedRedefinitionRequest request) {
                return approval.allowsAfterRedefinition(request) && inspect(request);
            }

            private boolean inspect(final EnhancedRedefinitionRequest request) {
                try {
                    final Inspection inspection = new Inspection(request);
                    inspection.contexts(Objects.requireNonNull(context.get(), "live context"));
                    inspection.shared(loader);
                    return inspection.safe && inspection.contextFactories.containsAll(inspection.handlerFactories);
                } catch (final ReflectiveOperationException | RuntimeException | LinkageError failure) {
                    return false;
                }
            }
        };
    }

    private static final class Inspection {
        private final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> holders = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Class<?>> cachedClasses = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Type> propertyTypes = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Type> declaredProperties = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> codecs = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> typeFactories = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> contextFactories = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> handlerFactories = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> inspectedContexts = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> inspectedConfigs = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> contextLoaders = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> bookkeeping = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Object> listenerState = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<String> changedNames;
        private final List<Class<?>> changedClasses;
        private boolean safe = true;
        private boolean holderFields;

        Inspection(final EnhancedRedefinitionRequest request) {
            changedNames = request.classChanges().stream().map(EnhancedRedefinitionRequest.ClassChange::binaryName)
                .toList();
            changedClasses = request.classChanges().stream().flatMap(change -> change.loadedClass().stream()).toList();
        }

        void contexts(final Object initial) throws ReflectiveOperationException {
            final Set<Object> contexts = Collections.newSetFromMap(new IdentityHashMap<>());
            Object context = initial;
            while (context != null) {
                if (!contexts.add(context) || contexts.size() > 100) {
                    throw new IllegalStateException("Cyclic or excessive context hierarchy");
                }
                inspectedContexts.add(context);
                contextLoaders.add(invoke(context, "getClassLoader"));
                final Object factory = invoke(context, "getBeanFactory");
                contextFactories.add(factory);
                final String[] names = (String[]) invoke(factory, "getSingletonNames");
                for (final String name : names) {
                    final Object completed = singleton(factory, name);
                    if (completed == null) { safe = false; continue; }
                    bean(completed);
                }
                // Only already-created FactoryBean products. Never call getBean/getObject.
                final Field products = field(factory.getClass(), "factoryBeanObjectCache");
                if (products != null) {
                    final Map<?, ?> cachedProducts = (Map<?, ?>) value(products, factory);
                    for (final Object product : cachedProducts.values()) {
                        bean(product);
                    }
                }
                shared((ClassLoader) invoke(context, "getClassLoader"));
                context = invoke(context, "getParent");
            }
        }

        void bean(final Object candidate) throws ReflectiveOperationException {
            if (candidate != null && passiveBootInfrastructure(candidate)) { return; }
            if (candidate != null && candidate.getClass() == load(
                "org.springframework.context.annotation.ConfigurationClassParser$ImportStack",
                candidate.getClass().getClassLoader()) && frameworkHolder(candidate.getClass())) { return; }
            if (ownershipValue(candidate)) {
                consider(candidate, 0);
            } else {
                holder(candidate, 0);
            }
        }

        boolean ownershipValue(final Object candidate) {
            return candidate != null && (relevant(candidate.getClass()) || codecState(candidate.getClass())
                || candidate instanceof Map<?, ?> || candidate instanceof Iterable<?> || candidate instanceof Object[]
                || candidate instanceof AtomicReference<?> || candidate.getClass() == Optional.class
                || candidate instanceof AtomicReferenceArray<?>
                || candidate instanceof AtomicStampedReference<?> || candidate instanceof AtomicMarkableReference<?>
                || candidate instanceof Map.Entry<?, ?>
                || named(candidate.getClass(), "org.springframework.context.event.AbstractApplicationEventMulticaster")
                || named(candidate.getClass(), "org.springframework.context.ApplicationEvent")
                || named(candidate.getClass(), "org.springframework.validation.ObjectError")
                || named(candidate.getClass(), "java.beans.PropertyEditorSupport")
                || named(candidate.getClass(), "org.springframework.beans.factory.config.TypedStringValue")
                || named(candidate.getClass(), "org.springframework.beans.factory.config.BeanReference")
                || named(candidate.getClass(), "org.springframework.beans.BeanWrapperImpl")
                || named(candidate.getClass(), "org.springframework.util.function.SingletonSupplier")
                || named(candidate.getClass(), "org.springframework.beans.PropertyValue")
                || named(candidate.getClass(), "org.springframework.beans.BeanMetadataAttribute")
                || named(candidate.getClass(), "org.springframework.beans.BeanMetadataAttributeAccessor")
                || named(candidate.getClass(), "org.springframework.beans.factory.config.ConstructorArgumentValues")
                || named(candidate.getClass(), "org.springframework.beans.factory.config.ConstructorArgumentValues$ValueHolder")
                || named(candidate.getClass(), "org.springframework.http.MediaType")
                || named(candidate.getClass(), "org.springframework.web.context.support.ServletContextScope")
                || named(candidate.getClass(), "org.springframework.aop.framework.Advised"));
        }

        void holder(final Object candidate, final int depth) throws ReflectiveOperationException {
            if (candidate == null) { return; }
            if (candidate.getClass().getClassLoader() == null) {
                // Bootstrap origin does not establish empty ownership. Keep intrinsic scalars,
                // but let the ordinary retained-state checks veto unknown JDK holders.
                consider(candidate, depth);
                return;
            }
            if (frameworkHolder(candidate.getClass()) || !holders.add(candidate)) { return; }
            final boolean configuration = enhancedConfiguration(candidate);
            if (depth > 8 || holders.size() > 10000 || proxy(candidate.getClass()) && !configuration) {
                throw new IllegalStateException("Cannot prove passive Jackson holder ownership");
            }
            // One application-holder hop only. Existing consider checks classify the field values;
            // they do not recursively inspect further unrecognized application objects.
            final boolean previous = holderFields;
            holderFields = true;
            try {
                for (Class<?> current = configuration ? candidate.getClass().getSuperclass() : candidate.getClass();
                    current != null; current = current.getSuperclass()) {
                    if (frameworkHolder(current)) { safe = false; return; }
                    for (final Field member : current.getDeclaredFields()) {
                        if (!Modifier.isStatic(member.getModifiers()) && !member.getType().isPrimitive()) {
                            consider(value(member, candidate), depth + 1);
                        }
                    }
                }
            } finally {
                holderFields = previous;
            }
        }

        boolean enhancedConfiguration(final Object candidate) throws ReflectiveOperationException {
            final Class<?> type = candidate.getClass();
            final Class<?> marker = load(
                "org.springframework.context.annotation.ConfigurationClassEnhancer$EnhancedConfiguration", type.getClassLoader());
            final Class<?>[] interfaces = type.getInterfaces();
            if (marker == null || interfaces.length != 1 || interfaces[0] != marker
                || type.getSuperclass() == null || proxy(type.getSuperclass())
                || !type.getName().startsWith(type.getSuperclass().getName() + "$$SpringCGLIB$$")) { return false; }
            // Only Spring's generated layer is infrastructure. Validate callback identities before
            // skipping it, then inspect the original application's fields with the usual hop budget.
            final Object[] callbacks = (Object[]) read(load(
                "org.springframework.context.annotation.ConfigurationClassEnhancer", type.getClassLoader()), null, "CALLBACKS");
            final List<String> callbackTypes = List.of(
                "org.springframework.context.annotation.ConfigurationClassEnhancer$BeanMethodInterceptor",
                "org.springframework.context.annotation.ConfigurationClassEnhancer$BeanFactoryAwareMethodInterceptor",
                "org.springframework.cglib.proxy.NoOp$1");
            if (callbacks.length != callbackTypes.size()) { return false; }
            for (int index = 0; index < callbacks.length; index++) {
                if (callbacks[index] == null || callbacks[index].getClass() != load(callbackTypes.get(index), type.getClassLoader())
                    || !scalarState(callbacks[index])) { return false; }
            }
            for (final Field member : type.getDeclaredFields()) {
                if (Modifier.isStatic(member.getModifiers()) || member.getType().isPrimitive()) { continue; }
                if (member.getName().equals("$$beanFactory") && member.getType() == load(
                    "org.springframework.beans.factory.BeanFactory", type.getClassLoader())) { continue; }
                boolean recognized = false;
                for (int index = 0; index < callbacks.length; index++) {
                    if (member.getName().equals("CGLIB$CALLBACK_" + index)) {
                        final Object callback = value(member, candidate);
                        recognized = callback == null || callback == callbacks[index];
                        break;
                    }
                }
                if (!recognized) { throw new IllegalStateException("Unknown enhanced configuration state"); }
            }
            return true;
        }

        boolean frameworkHolder(final Class<?> type) {
            // Preserve the existing infrastructure boundary by defining origin, not an application-spoofable package name.
            final var source = type.getProtectionDomain().getCodeSource();
            if (source == null) { return false; }
            for (final String anchor : List.of("org.springframework.core.SpringVersion",
                "org.springframework.context.ApplicationContext", "org.springframework.beans.factory.BeanFactory",
                "org.springframework.http.converter.HttpMessageConverter", "org.apache.commons.logging.Log",
                "org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter",
                JACKSON_2, JACKSON_3, "com.fasterxml.jackson.core.JsonFactory", "tools.jackson.core.TokenStreamFactory")) {
                final Class<?> framework = load(anchor, type.getClassLoader());
                if (framework != null && type.getName().startsWith(anchor.startsWith("org.springframework.")
                    ? "org.springframework." : framework.getPackageName() + ".")
                    && source.equals(framework.getProtectionDomain().getCodeSource())) { return true; }
            }
            return false;
        }

        boolean exactInspectedClass(final Class<?> type, final String name) {
            for (final Object loader : contextLoaders) {
                if (loader instanceof ClassLoader classLoader && type == load(name, classLoader)) {
                    return true;
                }
            }
            return false;
        }

        boolean passiveBootInfrastructure(final Object candidate) throws ReflectiveOperationException {
            // Exact passive singleton roles only, never the whole Boot JAR or a subclass.
            final Class<?> type = candidate.getClass();
            if (exactInspectedClass(type, "org.springframework.boot.autoconfigure.task.TaskExecutionProperties")
                || exactInspectedClass(type, "grails.core.DefaultGrailsApplication")) {
                return true;
            }
            final Class<?> boot = load("org.springframework.boot.SpringApplication", type.getClassLoader());
            if (boot == null) { return false; }
            if (type == load("org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport", boot.getClassLoader())) {
                // The report lives in autoconfigure, not Boot's core JAR. Inspect only exact
                // bookkeeping nodes and known conditions, never report/condition callbacks.
                conditionReport(candidate);
                return true;
            }
            if (type == load("org.springframework.boot.autoconfigure.SharedMetadataReaderFactoryContextInitializer$SharedMetadataReaderFactoryBean",
                boot.getClassLoader())) {
                final String prefix = "org.springframework.core.type.classreading.";
                final Object reader = read(candidate, "metadataReaderFactory");
                if (reader == null || reader.getClass() != load(prefix + "CachingMetadataReaderFactory", boot.getClassLoader())
                    || !inspectedContexts.contains(read(reader, "resourceLoader"))) { safe = false; return true; }
                final Object delegate = read(reader, "delegate");
                if (delegate == null || delegate.getClass() != load(prefix + "SimpleMetadataReaderFactory", boot.getClassLoader())
                    || read(delegate, "resourceLoader") != read(reader, "resourceLoader")) { safe = false; return true; }
                final Object cache = read(reader, "metadataReaderCache");
                if (cache == null || cache.getClass() != load(prefix + "CachingMetadataReaderFactory$LocalResourceCache", boot.getClassLoader())
                    || !Integer.valueOf(0).equals(reportCollectionField(cache, "size"))) { safe = false; }
                else { emptyReportArray(reportCollectionField(cache, "table")); }
                return true;
            }
            final String anchor = switch (type.getName()) {
                case "org.springframework.boot.web.context.servlet.ApplicationServletEnvironment" -> boot.getName();
                case "org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory" -> "org.springframework.boot.tomcat.TomcatWebServer";
                case "org.springframework.boot.web.server.context.WebServerGracefulShutdownLifecycle",
                    "org.springframework.boot.web.server.servlet.context.WebServerStartStopLifecycle" -> "org.springframework.boot.web.server.WebServer";
                case "org.apache.catalina.core.ApplicationContextFacade", "org.apache.catalina.webresources.StandardRoot",
                    "org.apache.catalina.core.DefaultInstanceManager", "org.apache.tomcat.util.threads.ScheduledThreadPoolExecutor",
                    "org.apache.tomcat.util.scan.StandardJarScanner" -> "org.apache.catalina.startup.Tomcat";
                default -> null;
            };
            if (anchor != null && type == load(type.getName(), boot.getClassLoader())) {
                final Class<?> framework = load(anchor, boot.getClassLoader());
                if (framework == null || framework.getProtectionDomain().getCodeSource() == null
                    || !framework.getProtectionDomain().getCodeSource().equals(type.getProtectionDomain().getCodeSource())) { return false; }
                if (type.getName().equals("org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory")) {
                    for (final String slot : List.of("engineValves", "contextValves", "contextLifecycleListeners",
                        "contextCustomizers", "connectorCustomizers", "protocolHandlerCustomizers", "additionalConnectors")) {
                        emptyServerExtensions(read(candidate, slot));
                    }
                    final Object settings = read(candidate, "settings");
                    if (settings == null || settings.getClass() != load("org.springframework.boot.web.server.servlet.ServletWebServerSettings",
                        boot.getClassLoader())) { safe = false; }
                    else {
                        emptyServerExtensions(read(settings, "initializers"));
                        emptyServerExtensions(read(settings, "cookieSameSiteSuppliers"));
                    }
                    final Object resources = read(candidate, "resourceLoader");
                    if (resources != null && !inspectedContexts.contains(resources) || read(candidate, "sslBundles") != null) { safe = false; }
                } else if (type.getName().equals("org.apache.tomcat.util.scan.StandardJarScanner")) {
                    final Object filter = read(candidate, "jarScanFilter");
                    if (filter == null || filter.getClass() != load("org.apache.tomcat.util.scan.StandardJarScanFilter",
                        boot.getClassLoader())) { safe = false; }
                    else {
                        for (final Field member : filter.getClass().getDeclaredFields()) {
                            if (Modifier.isStatic(member.getModifiers()) || member.getType().isPrimitive()) { continue; }
                            final Object retained = value(member, filter);
                            if (member.getName().equals("configurationLock")) {
                                if (retained == null || retained.getClass() != java.util.concurrent.locks.ReentrantReadWriteLock.class) {
                                    safe = false;
                                }
                            } else {
                                passiveBookkeeping(retained, boot.getClassLoader(), false, 0);
                            }
                        }
                    }
                }
                return true;
            }
            if (boot.getProtectionDomain().getCodeSource() == null
                || !boot.getProtectionDomain().getCodeSource().equals(type.getProtectionDomain().getCodeSource())) { return false; }
            return List.of("org.springframework.boot.DefaultApplicationArguments", "org.springframework.boot.ApplicationEnvironment",
                "org.springframework.boot.logging.java.JavaLoggingSystem",
                "org.springframework.boot.logging.logback.LogbackLoggingSystem",
                "org.springframework.boot.logging.log4j2.Log4J2LoggingSystem",
                "org.springframework.boot.logging.LoggerGroups",
                "org.springframework.boot.context.logging.LoggingApplicationListener$Lifecycle").contains(type.getName())
                && type == load(type.getName(), boot.getClassLoader());
        }

        void emptyServerExtensions(final Object extensions) {
            if (extensions == null || extensions.getClass() != java.util.ArrayList.class
                && extensions.getClass() != java.util.LinkedHashSet.class
                || !((java.util.Collection<?>) extensions).isEmpty()) { safe = false; }
        }

        void conditionReport(final Object report) throws ReflectiveOperationException {
            for (final Field member : report.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(member.getModifiers()) || member.getType().isPrimitive()) { continue; }
                final Object retained = value(member, report);
                switch (member.getName()) {
                    case "outcomes" -> {
                        if (retained == null || retained.getClass() != java.util.TreeMap.class
                            || reportCollectionField(retained, "comparator") != null) { safe = false; }
                        else { passiveBookkeeping(retained, report.getClass().getClassLoader(), true, 0); }
                    }
                    case "exclusions" -> {
                        if (retained == null || retained.getClass() != java.util.ArrayList.class) { safe = false; }
                        else { passiveBookkeeping(retained, report.getClass().getClassLoader(), true, 0); }
                    }
                    case "unconditionalClasses" -> {
                        if (retained == null || retained.getClass() != java.util.HashSet.class) { safe = false; }
                        else { passiveBookkeeping(retained, report.getClass().getClassLoader(), true, 0); }
                    }
                    case "parent" -> { if (retained != null) { safe = false; } }
                    default -> safe = false;
                }
            }
        }

        void passiveBookkeeping(final Object candidate, final ClassLoader loader, final boolean report, final int depth)
            throws ReflectiveOperationException {
            if (candidate == null || candidate.getClass() == String.class || candidate.getClass() == Object.class) { return; }
            if (!bookkeeping.add(candidate)) { return; }
            if (depth > 64 || bookkeeping.size() > 10000) { throw new IllegalStateException("Bookkeeping discovery bound exceeded"); }
            final Class<?> type = candidate.getClass();
            if (candidate instanceof Object[] array) {
                for (final Object element : array) { passiveBookkeeping(element, loader, report, depth + 1); }
                return;
            }
            final String name = type.getName();
            final boolean collection = List.of("java.util.TreeMap", "java.util.TreeMap$Entry", "java.util.TreeMap$EntrySet",
                "java.util.ArrayList", "java.util.HashSet", "java.util.LinkedHashSet", "java.util.HashMap",
                "java.util.LinkedHashMap", "java.util.HashMap$Node", "java.util.HashMap$TreeNode",
                "java.util.LinkedHashMap$Entry", "java.util.HashMap$EntrySet", "java.util.LinkedHashMap$LinkedEntrySet",
                "java.util.HashMap$KeySet", "java.util.LinkedHashMap$LinkedKeySet")
                .contains(name) && type == load(name, null);
            final String prefix = "org.springframework.boot.autoconfigure.condition.";
            final boolean metadata = report && List.of(prefix + "ConditionEvaluationReport$ConditionAndOutcomes",
                prefix + "ConditionEvaluationReport$ConditionAndOutcome", prefix + "ConditionOutcome", prefix + "ConditionMessage")
                .contains(name) && type == load(name, loader);
            final boolean condition = report && List.of(prefix + "OnClassCondition", prefix + "OnBeanCondition",
                prefix + "OnWebApplicationCondition", prefix + "OnPropertyCondition", prefix + "OnResourceCondition",
                prefix + "OnExpressionCondition", prefix + "OnJavaCondition", prefix + "OnJndiCondition",
                prefix + "OnThreadingCondition", prefix + "ConditionEvaluationReport$AncestorsMatchedCondition",
                "org.springframework.boot.autoconfigure.context.MessageSourceAutoConfiguration$ResourceBundleCondition",
                "org.springframework.boot.autoconfigure.info.ProjectInfoAutoConfiguration$GitResourceAvailableCondition",
                "org.springframework.boot.autoconfigure.task.TaskExecutorConfigurations$OnExecutorCondition")
                .contains(name) && type == load(name, loader);
            if (!collection && !metadata && !condition) { safe = false; return; }
            if (type == java.util.TreeMap.class && reportCollectionField(candidate, "comparator") != null) { safe = false; return; }
            for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
                for (final Field member : owner.getDeclaredFields()) {
                    if (Modifier.isStatic(member.getModifiers()) || member.getType().isPrimitive()) { continue; }
                    final Object retained = collection ? reportCollectionField(candidate, member.getName()) : value(member, candidate);
                    if (condition && member.getName().equals("logger")) {
                        if (retained == null || !List.of("org.apache.commons.logging.LogAdapter$JavaUtilLog",
                            "org.apache.commons.logging.LogAdapter$Slf4jLog", "org.apache.commons.logging.LogAdapter$Slf4jLocationAwareLog",
                            "org.apache.commons.logging.LogAdapter$Log4jLog", "org.apache.commons.logging.impl.Jdk14Logger",
                            "org.apache.commons.logging.impl.Slf4jLogFactory$Slf4jLog",
                            "org.apache.commons.logging.impl.Slf4jLogFactory$Slf4jLocationAwareLog",
                            "org.apache.commons.logging.impl.SLF4JLog", "org.apache.commons.logging.impl.SLF4JLocationAwareLog")
                            .contains(retained.getClass().getName())
                            || retained.getClass() != load(retained.getClass().getName(), retained.getClass().getClassLoader())) { safe = false; }
                    } else if (condition && member.getName().equals("beanFactory")) {
                        if (retained != null && !contextFactories.contains(retained)) { safe = false; }
                    } else if (condition && member.getName().equals("beanClassLoader")) {
                        if (retained != null && retained != loader) { safe = false; }
                    } else if (condition && member.getName().equals("configurationPhase")) {
                        final Class<?> phase = load("org.springframework.context.annotation.ConfigurationCondition$ConfigurationPhase", loader);
                        if (retained != read(phase, null, "PARSE_CONFIGURATION")
                            && retained != read(phase, null, "REGISTER_BEAN")) { safe = false; }
                    } else {
                        passiveBookkeeping(retained, loader, report, depth + 1);
                    }
                }
            }
        }

        void emptyReportArray(final Object retained) {
            if (retained == null) { return; }
            if (!(retained instanceof Object[] array)) { safe = false; return; }
            for (final Object element : array) {
                if (element != null) { safe = false; return; }
            }
        }

        void consider(final Object candidate, final int depth) throws ReflectiveOperationException {
            if (candidate != null && (inspectedContexts.contains(candidate)
                || passiveBootInfrastructure(candidate))) { return; }
            if (candidate != null && named(candidate.getClass(), "org.springframework.web.context.support.ServletContextScope")) {
                if (candidate.getClass() != load("org.springframework.web.context.support.ServletContextScope",
                    candidate.getClass().getClassLoader()) || !frameworkHolder(candidate.getClass())) { safe = false; return; }
                if (!seen.add(candidate)) { return; }
                if (depth > 8 || seen.size() > 10000) { throw new IllegalStateException("Jackson discovery bound exceeded"); }
                consider(read(candidate, "servletContext"), depth + 1);
                consider(read(candidate, "destructionCallbacks"), depth + 1);
                return;
            }
            if (candidate != null && !ownershipValue(candidate)) {
                final Class<?> type = candidate.getClass();
                if (type == String.class || type == Class.class || type == Boolean.class || type == Byte.class
                    || type == Short.class || type == Integer.class || type == Long.class || type == Float.class
                    || type == Double.class || type == Character.class || type == java.io.File.class
                    || candidate == java.nio.charset.StandardCharsets.UTF_8
                    || candidate == java.nio.charset.StandardCharsets.ISO_8859_1
                    || candidate == java.nio.charset.StandardCharsets.US_ASCII
                    || candidate == java.nio.charset.StandardCharsets.UTF_16
                    || candidate == java.nio.charset.StandardCharsets.UTF_16BE
                    || candidate == java.nio.charset.StandardCharsets.UTF_16LE || scalarState(candidate)) { return; }
                // Containers do not consume the one application-holder hop. Retained framework/JDK
                // objects are not empty merely because of their origin; unknown state must veto.
                if (holderFields || type.getClassLoader() == null || frameworkHolder(type)) { safe = false; }
                else { holder(candidate, depth); }
                return;
            }
            if (candidate == null || !seen.add(candidate)) {
                return;
            }
            if (depth > 8 || seen.size() > 10000) {
                throw new IllegalStateException("Jackson discovery bound exceeded");
            }
            final Class<?> type = candidate.getClass();
            final Class<?> advised = load("org.springframework.aop.framework.Advised", type.getClassLoader());
            if ((advised == null || !advised.isInstance(candidate)) && proxy(type)) {
                throw new IllegalStateException("Cannot inspect opaque Jackson holder without obtaining target");
            }
            if (advised != null && advised.isInstance(candidate)) {
                if (candidate instanceof Map<?, ?> || candidate instanceof Iterable<?>) {
                    throw new IllegalStateException("Cannot inspect proxied Jackson ownership container without obtaining target");
                }
                // Unknown sources can delegate getTargetClass() to a lazy source and initialize its bean.
                final Object configuration = passiveAdvisedConfiguration(candidate);
                advisors(configuration, depth);
                final Object source = read(configuration, "targetSource");
                final Class<?> target = passiveTargetClass(source);
                if (target == null || relevant(target) || relevant(type) || codecState(type) || codecState(target) || proxy(target)
                    || Map.class.isAssignableFrom(target) || Iterable.class.isAssignableFrom(target)
                    || AtomicReference.class.isAssignableFrom(target) || target == Optional.class
                    || Object[].class.isAssignableFrom(target) || !scalarTargetFields(target)) {
                    throw new IllegalStateException("Cannot inspect proxied Jackson holder without obtaining target");
                }
                return;
            }
            if (candidate instanceof Reference<?>) {
                // Read only exact JDK holders. Subclasses and other reference kinds have opaque state.
                // Never call get(), clear() or enqueue(), including SoftReference's timestamp-updating get().
                if (type != WeakReference.class && type != SoftReference.class) { safe = false; }
                else { consider(referenceValue(candidate), depth + 1); }
                return;
            }
            if (candidate instanceof AtomicReference<?>) {
                // Only the exact JDK holder has no additional opaque retained state. Never call get().
                if (type != AtomicReference.class) { safe = false; }
                else { consider(atomicReferenceValue(candidate), depth + 1); }
                return;
            }
            if (candidate instanceof AtomicStampedReference<?> || candidate instanceof AtomicMarkableReference<?>
                || candidate instanceof AtomicReferenceArray<?>) {
                // Bootstrap tuples/arrays can retain independent writers. Their state is not established here.
                safe = false;
                return;
            }
            if (type == Optional.class) {
                consider(optionalValue(candidate), depth + 1);
                return;
            }
            if (named(type, "org.springframework.context.event.AbstractApplicationEventMulticaster")) {
                multicaster(candidate);
                return;
            }
            if (named(type, "org.springframework.context.ApplicationEvent")
                || named(type, "org.springframework.validation.ObjectError")
                || named(type, "java.beans.PropertyEditorSupport")
                || named(type, "org.springframework.beans.factory.config.TypedStringValue")
                || named(type, "org.springframework.beans.factory.config.BeanReference")
                || named(type, "org.springframework.beans.BeanWrapperImpl")) {
                // Events retain arbitrary EventObject.source state, not just PayloadApplicationEvent payloads.
                // ObjectError also retains arbitrary source state through wrap(), including in FieldError.
                // PropertyEditorSupport.source can retain independent codecs, including in stock Spring editors.
                // TypedStringValue.source also directly retains arbitrary state, despite its framework origin.
                // Both runtime BeanReference implementations retain arbitrary source state, not just bean names.
                // Ownership is unproved for these wrappers and subclasses. Never invoke source/payload/bean getters.
                safe = false;
                return;
            }
            if (named(type, "org.springframework.util.function.SingletonSupplier")) {
                if (type != load("org.springframework.util.function.SingletonSupplier", type.getClassLoader())
                    || !frameworkHolder(type)) { safe = false; return; }
                // Suppliers may retain independent codecs even after initialization. Their output
                // is unproved, so veto configured callbacks without invoking get()/obtain().
                if (read(candidate, "instanceSupplier") != null || read(candidate, "defaultSupplier") != null) {
                    safe = false;
                }
                consider(read(candidate, "singletonInstance"), depth + 1);
                return;
            }
            if (candidate instanceof Map.Entry<?, ?>) {
                // Even bootstrap entries can retain arbitrary referents. Do not call entry accessors
                // or permit an entry to hide another application hop.
                safe = false;
                return;
            }
            if (named(type, "org.springframework.http.MediaType")) {
                if (type != load("org.springframework.http.MediaType", type.getClassLoader())) { safe = false; return; }
                final Object charset = read(candidate, "resolvedCharset");
                if (charset != null && charset != java.nio.charset.StandardCharsets.UTF_8
                    && charset != java.nio.charset.StandardCharsets.ISO_8859_1
                    && charset != java.nio.charset.StandardCharsets.US_ASCII
                    && charset != java.nio.charset.StandardCharsets.UTF_16
                    && charset != java.nio.charset.StandardCharsets.UTF_16BE
                    && charset != java.nio.charset.StandardCharsets.UTF_16LE) { safe = false; }
                consider(read(candidate, "parameters"), depth + 1);
                return;
            }
            if (named(type, "org.springframework.beans.PropertyValue")
                || named(type, "org.springframework.beans.BeanMetadataAttribute")
                || named(type, "org.springframework.beans.BeanMetadataAttributeAccessor")
                || named(type, "org.springframework.beans.factory.config.ConstructorArgumentValues")
                || named(type, "org.springframework.beans.factory.config.ConstructorArgumentValues$ValueHolder")) {
                if (!List.of("org.springframework.beans.PropertyValue", "org.springframework.beans.BeanMetadataAttribute",
                    "org.springframework.beans.BeanMetadataAttributeAccessor",
                    "org.springframework.beans.factory.config.ConstructorArgumentValues",
                    "org.springframework.beans.factory.config.ConstructorArgumentValues$ValueHolder").contains(type.getName())
                    || type != load(type.getName(), type.getClassLoader())) {
                    safe = false;
                    return;
                }
                // Exact Spring metadata is an ownership wrapper, not empty infrastructure. Inspect
                // all retained fields, including value/convertedValue and inherited source/attributes.
                // Preserve the current application-hop budget; never invoke getValue() or conversion.
                for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
                    for (final Field member : owner.getDeclaredFields()) {
                        if (!Modifier.isStatic(member.getModifiers()) && !member.getType().isPrimitive()) {
                            consider(value(member, candidate), depth + 1);
                        }
                    }
                }
                return;
            }
            // Jackson holders may also be containers. Classify them before invoking container code.
            if (mapper(type)) {
                caches(candidate);
                return;
            }
            if (named(type, "tools.jackson.core.TokenStreamFactory")) {
                // Jackson 3 factories have no mapper codec, but can independently retain decorators.
                // Reuse the mapper-owned passive checks so exact stock JSON factories stay eligible.
                streamFactory(candidate, null, "tools.jackson", false);
                return;
            }
            for (final String prefix : List.of("com.fasterxml.jackson", "tools.jackson")) {
                if (named(type, prefix + ".core.util.RecyclerPool")) {
                    recyclerPool(candidate, prefix, prefix.equals("com.fasterxml.jackson"), type.getClassLoader());
                    return;
                }
                if (named(type, prefix + ".core.util.BufferRecycler")) {
                    // Exact recyclers contain buffers and their pool; subclasses have opaque state.
                    final Object owner = bufferRecyclerPool(candidate, prefix, type.getClassLoader());
                    if (safe) { recyclerPool(owner, prefix, prefix.equals("com.fasterxml.jackson"), type.getClassLoader()); }
                    return;
                }
                if (named(type, prefix + ".core.ErrorReportConfiguration")) {
                    errorReport(candidate, prefix, type.getClassLoader());
                    return;
                }
            }
            if (named(type, "com.fasterxml.jackson.databind.ser.PropertyFilter")
                || named(type, "tools.jackson.databind.ser.PropertyFilter")) {
                propertyFilter(candidate);
                return;
            }
            if (decorator(type)
                || named(type, "com.fasterxml.jackson.core.JsonFactory")
                || named(type, "com.fasterxml.jackson.core.JsonGenerator")
                || named(type, "tools.jackson.core.JsonGenerator")
                || named(type, "com.fasterxml.jackson.core.JsonParser")
                || named(type, "tools.jackson.core.JsonParser")
                || named(type, "com.fasterxml.jackson.databind.MappingIterator")
                || named(type, "tools.jackson.databind.MappingIterator")
                || named(type, "com.fasterxml.jackson.databind.ObjectWriter")
                || named(type, "tools.jackson.databind.ObjectWriter")
                || named(type, "com.fasterxml.jackson.databind.SequenceWriter")
                || named(type, "tools.jackson.databind.SequenceWriter")
                || named(type, "com.fasterxml.jackson.databind.ObjectReader")
                || named(type, "tools.jackson.databind.ObjectReader")) {
                // Independent decorators/factories/generators/parsers retain codecs or contexts; iterators/readers/writers retain codecs/configuration.
                // Their complete dependencies are not established here; never execute or flush them.
                safe = false;
            } else if (named(type, "com.fasterxml.jackson.databind.Module")
                || named(type, "tools.jackson.databind.JacksonModule")) {
                final String prefix = named(type, "com.fasterxml.jackson.databind.Module")
                    ? "com.fasterxml.jackson" : "tools.jackson";
                final boolean frameworkDefault = type == load(prefix.equals("com.fasterxml.jackson")
                    ? "org.springframework.boot.jackson2.JsonComponentModule"
                    : "org.springframework.boot.jackson.JacksonComponentModule", type.getClassLoader())
                    || type == load(prefix.equals("com.fasterxml.jackson")
                        ? "org.springframework.boot.jackson2.JsonMixinModule"
                        : "org.springframework.boot.jackson.JacksonMixinModule", type.getClassLoader());
                if ((!frameworkDefault && type != load(prefix + ".databind.module.SimpleModule", type.getClassLoader()))
                    || read(candidate, "_valueInstantiators") != null
                    || read(candidate, "_keyDeserializers") != null
                    || read(candidate, "_serializers") != null
                    || read(candidate, "_keySerializers") != null
                    || read(candidate, "_deserializers") != null
                    || read(candidate, "_serializerModifier") != null
                    || read(candidate, "_deserializerModifier") != null
                    || read(candidate, "_abstractTypes") != null
                    || frameworkDefault && (read(candidate, "_subtypes") != null
                        || read(candidate, "_namingStrategy") != null)
                    || prefix.equals("tools.jackson") && (read(candidate, "_defaultNullValueSerializer") != null
                        || read(candidate, "_defaultNullKeySerializer") != null)) {
                    // Standalone modules can seed a lazy mapper after mutation. Never execute registrations.
                    safe = false;
                } else {
                    moduleMixIns(read(candidate, "_mixins"), type.getClassLoader());
                }
            } else if (named(type, "com.fasterxml.jackson.databind.introspect.AnnotatedWithParams")
                || named(type, "tools.jackson.databind.introspect.AnnotatedWithParams")) {
                // Converter-owned creator callbacks bypass codec slots. Only exact native metadata
                // wrappers have established retained-state safety; never execute creator accessors.
                if (!standardJacksonType(type, ".introspect.AnnotatedConstructor")
                    && !standardJacksonType(type, ".introspect.AnnotatedMethod")) { safe = false; }
            } else if (named(type, "com.fasterxml.jackson.databind.util.Converter")
                || named(type, "tools.jackson.databind.util.Converter") || codecState(type)) {
                // Independently owned codecs survive mapper cache eviction. Their ownership is not
                // limited to mapper fields: converters can retain them directly or inside containers.
                safe = false;
            } else if (relevant(type)) {
                // Converter/adapter ownership, including one passive hop through application state.
                for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                    for (final Field field : current.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) { continue; }
                        // Erased declarations can still retain Jackson codecs. Read fields, never converters/accessors.
                        final Object retained = value(field, candidate);
                        if (ownershipValue(retained)
                            || !frameworkHolder(current)
                            || field.getName().equals("messageConverters")
                            || field.getName().equals("partConverters")
                            || field.getName().equals("mapperRegistrations")
                            || field.getName().equals("objectMapperRegistrations")) {
                            consider(retained, depth + 1);
                        } else {
                            holder(retained, depth + 1);
                        }
                    }
                }
            } else if (candidate instanceof Object[] array) {
                for (final Object nested : array) {
                    consider(nested, depth + 1);
                }
            } else if (candidate instanceof Map<?, ?> map) {
                // Spring registers these JDK objects in every context. Only the immutable environment
                // singleton is intrinsically string-only; Properties can retain arbitrary values/defaults.
                if (candidate == System.getenv()) { return; }
                if (type == Collections.unmodifiableMap(Map.of()).getClass()) {
                    consider(unmodifiableMapValue(candidate), depth + 1);
                    return;
                }
                if (type == java.util.Properties.class) { consider(propertiesDefaults(candidate), depth + 1); }
                // Establish exact callback-free ownership containers before any traversal or size query.
                if (type != java.util.HashMap.class && type != java.util.LinkedHashMap.class
                    && type != java.util.Properties.class
                    && type != java.util.concurrent.ConcurrentHashMap.class
                    && type != Collections.emptyMap().getClass() && type != Collections.singletonMap("", "").getClass()
                    && type != Map.of().getClass() && type != Map.of("", "").getClass()) {
                    safe = false;
                    return;
                }
                for (final var entry : map.entrySet()) {
                    consider(entry.getKey(), depth + 1);
                    consider(entry.getValue(), depth + 1);
                }
            } else if (candidate instanceof Iterable<?> values) {
                if (type != java.util.ArrayList.class && type != java.util.LinkedList.class
                    && type != java.util.LinkedHashSet.class && type != java.util.HashSet.class
                    && type != java.util.Arrays.asList().getClass()
                    && type != Collections.emptyList().getClass() && type != Collections.singletonList("").getClass()
                    && type != List.of().getClass() && type != List.of("").getClass()) {
                    safe = false;
                    return;
                }
                for (final Object nested : values) {
                    consider(nested, depth + 1);
                }
            }
        }

        void multicaster(final Object candidate) throws ReflectiveOperationException {
            final Class<?> type = candidate.getClass();
            final String prefix = "org.springframework.context.event.";
            if (type != load(prefix + "SimpleApplicationEventMulticaster", type.getClassLoader())
                || !frameworkHolder(type)) { safe = false; return; }
            // Only an exact multicaster with passively proved listener ownership is eligible.
            // Read retrievers directly; their getters resolve beans and execute listener callbacks.
            final Object retriever = read(candidate, "defaultRetriever");
            listenerRetriever(retriever, candidate, "DefaultListenerRetriever");
            if (read(candidate, "taskExecutor") != null || read(candidate, "errorHandler") != null
                || read(candidate, "lazyLogger") != null) { safe = false; }
            final Object factory = read(candidate, "beanFactory");
            if (factory != null && !contextFactories.contains(factory)) { safe = false; }
            final Object loader = read(candidate, "beanClassLoader");
            if (loader != null && loader != type.getClassLoader() && !contextLoaders.contains(loader)) { safe = false; }
            final Object cache = read(candidate, "retrieverCache");
            if (cache == null || cache.getClass() != java.util.concurrent.ConcurrentHashMap.class
                || reportCollectionField(cache, "nextTable") != null) { safe = false; return; }
            final Object table = reportCollectionField(cache, "table");
            if (table == null) { return; }
            if (!(table instanceof Object[] nodes) || nodes.length > 10000) { safe = false; return; }
            final Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Object node : nodes) {
                while (node != null) {
                    if (node.getClass() != load("java.util.concurrent.ConcurrentHashMap$Node", null)
                        || !visited.add(node) || visited.size() > 10000) { safe = false; return; }
                    final Object key = reportCollectionField(node, "key");
                    if (key == null || key.getClass() != load(prefix + "AbstractApplicationEventMulticaster$ListenerCacheKey",
                        type.getClassLoader())) { safe = false; return; }
                    nativeListenerState(key, type.getClassLoader(), 0);
                    listenerRetriever(reportCollectionField(node, "val"), candidate, "CachedListenerRetriever");
                    node = reportCollectionField(node, "next");
                }
            }
        }

        void listenerRetriever(final Object retriever, final Object owner, final String kind)
            throws ReflectiveOperationException {
            if (retriever == null || retriever.getClass() != load(
                "org.springframework.context.event.AbstractApplicationEventMulticaster$" + kind,
                owner.getClass().getClassLoader()) || read(retriever, "this$0") != owner) { safe = false; return; }
            for (final String slot : List.of("applicationListeners", "applicationListenerBeans")) {
                final Object listeners = read(retriever, slot);
                if (listeners == null || listeners.getClass() != java.util.LinkedHashSet.class) { safe = false; continue; }
                final Object map = reportCollectionField(listeners, "map");
                if (map == null || map.getClass() != java.util.LinkedHashMap.class) { safe = false; continue; }
                final Object table = reportCollectionField(map, "table");
                if (table == null) { continue; }
                if (!(table instanceof Object[] nodes) || nodes.length > 10000) { safe = false; continue; }
                final Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Object node : nodes) {
                    while (node != null) {
                        if (node.getClass() != load("java.util.LinkedHashMap$Entry", null)
                            || !visited.add(node) || visited.size() > 10000) { safe = false; return; }
                        final Object retained = reportCollectionField(node, "key");
                        if (slot.equals("applicationListeners")) { nativeListenerState(retained, owner.getClass().getClassLoader(), 0); }
                        else {
                            final Object factory = read(owner, "beanFactory");
                            if (!(retained instanceof String name) || factory == null || !contextFactories.contains(factory)) { safe = false; }
                            else {
                                Object completed = singleton(factory, name.startsWith("&") ? name.substring(1) : name);
                                if (!name.startsWith("&") && completed != null
                                    && named(completed.getClass(), "org.springframework.beans.factory.FactoryBean")) {
                                    final Object products = read(factory, "factoryBeanObjectCache");
                                    if (products.getClass() != java.util.concurrent.ConcurrentHashMap.class) { safe = false; return; }
                                    completed = ((Map<?, ?>) products).get(name);
                                }
                                if (completed == null) { safe = false; }
                                else { nativeListenerState(completed, owner.getClass().getClassLoader(), 0); }
                            }
                        }
                        node = reportCollectionField(node, "next");
                    }
                }
            }
        }

        void nativeListenerState(final Object candidate, final ClassLoader loader, final int depth)
            throws ReflectiveOperationException {
            if (candidate == null || inspectedContexts.contains(candidate) || contextFactories.contains(candidate)
                || candidate == loader || candidate.getClass() == String.class || candidate.getClass() == Class.class
                || candidate.getClass() == Object.class || candidate.getClass() == Boolean.class
                || candidate.getClass() == Integer.class || candidate.getClass() == Long.class
                || candidate.getClass() == load("sun.reflect.generics.reflectiveObjects.TypeVariableImpl", null)
                || candidate.getClass() == load("org.springframework.boot.logging.LogLevel", loader)) { return; }
            if (!listenerState.add(candidate)) { return; }
            if (depth > 64 || listenerState.size() > 10000) { throw new IllegalStateException("Listener discovery bound exceeded"); }
            if (passiveBootInfrastructure(candidate)) { return; }
            final Class<?> type = candidate.getClass();
            final String name = type.getName();
            if (List.of("org.apache.commons.logging.impl.Jdk14Logger",
                "org.apache.commons.logging.LogAdapter$Slf4jLog",
                "org.apache.commons.logging.LogAdapter$Slf4jLocationAwareLog",
                "org.apache.commons.logging.LogAdapter$Log4jLog",
                "org.apache.commons.logging.impl.Slf4jLogFactory$Slf4jLog",
                "org.apache.commons.logging.impl.Slf4jLogFactory$Slf4jLocationAwareLog",
                "org.apache.commons.logging.impl.SLF4JLog",
                "org.apache.commons.logging.impl.SLF4JLocationAwareLog").contains(name)
                && type == load(name, type.getClassLoader())) { return; }
            if (candidate instanceof Object[] array) {
                for (final Object element : array) { nativeListenerState(element, loader, depth + 1); }
                return;
            }
            final boolean collection = List.of("java.util.ArrayList", "java.util.LinkedHashSet", "java.util.HashSet",
                "java.util.HashMap", "java.util.LinkedHashMap", "java.util.HashMap$Node", "java.util.LinkedHashMap$Entry",
                "java.util.ImmutableCollections$List12", "java.util.ImmutableCollections$ListN",
                "java.util.Collections$UnmodifiableRandomAccessList", "java.util.Collections$UnmodifiableList",
                "java.util.Collections$UnmodifiableMap").contains(name) && type == load(name, null);
            final boolean stock = List.of("org.springframework.boot.autoconfigure.logging.ConditionEvaluationReportLoggingListener",
                "org.springframework.boot.autoconfigure.logging.ConditionEvaluationReportLoggingListener$ConditionEvaluationReportListener",
                "org.springframework.boot.autoconfigure.logging.ConditionEvaluationReportLogger",
                "org.springframework.boot.web.server.context.ServerPortInfoApplicationContextInitializer",
                "org.springframework.boot.support.EnvironmentPostProcessorApplicationListener",
                "org.springframework.boot.support.AnsiOutputApplicationListener",
                "org.springframework.boot.context.logging.LoggingApplicationListener",
                "org.springframework.boot.autoconfigure.preinitialize.BackgroundPreinitializingApplicationListener",
                "org.springframework.boot.builder.ParentContextCloserApplicationListener",
                "org.springframework.boot.ClearCachesApplicationListener", "org.springframework.boot.context.FileEncodingApplicationListener",
                "org.springframework.boot.logging.DeferredLogs", "org.springframework.boot.logging.DeferredLog",
                "org.springframework.boot.logging.DeferredLog$Lines", "org.springframework.core.io.support.SpringFactoriesLoader",
                "org.springframework.context.event.AbstractApplicationEventMulticaster$ListenerCacheKey",
                "org.springframework.core.ResolvableType", "org.springframework.core.ResolvableType$SyntheticParameterizedType",
                "org.springframework.core.ResolvableType$TypeVariablesVariableResolver")
                .contains(name) && type == load(name, loader);
            final Class<?> boot = load("org.springframework.boot.SpringApplication", loader);
            final Class<?> autoconfigure = load("org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport", loader);
            final boolean nativeLambda = type.isHidden() && type.isSynthetic() && type.getProtectionDomain().getCodeSource() != null
                && (boot != null && type.getProtectionDomain().getCodeSource().equals(boot.getProtectionDomain().getCodeSource())
                    || autoconfigure != null && type.getProtectionDomain().getCodeSource().equals(autoconfigure.getProtectionDomain().getCodeSource()));
            if (!collection && !stock && !nativeLambda) { safe = false; return; }
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                for (final Field member : current.getDeclaredFields()) {
                    if (Modifier.isStatic(member.getModifiers()) || member.getType().isPrimitive()) { continue; }
                    nativeListenerState(collection ? reportCollectionField(candidate, member.getName()) : value(member, candidate),
                        loader, depth + 1);
                }
            }
        }

        void advisors(final Object configuration, final int depth) throws ReflectiveOperationException {
            final Object chainFactory = read(configuration, "advisorChainFactory");
            if (chainFactory == null || chainFactory.getClass() != load(
                "org.springframework.aop.framework.DefaultAdvisorChainFactory", configuration.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            for (Class<?> owner = chainFactory.getClass(); owner != null && owner != Object.class; owner = owner.getSuperclass()) {
                for (final Field member : owner.getDeclaredFields()) {
                    if (!Modifier.isStatic(member.getModifiers())
                        && (member.getType().isPrimitive() || value(member, chainFactory) != null)) {
                        safe = false;
                        return;
                    }
                }
            }
            final Object retained = read(configuration, "advisors");
            if (retained == null || retained.getClass() != java.util.ArrayList.class) { safe = false; return; }
            if (depth > 8 || ((List<?>) retained).size() > 10000) { throw new IllegalStateException("Jackson discovery bound exceeded"); }
            for (final Object advisor : (List<?>) retained) {
                if (advisor == null || advisor.getClass() != load("org.springframework.aop.support.DefaultPointcutAdvisor",
                    configuration.getClass().getClassLoader())) { safe = false; continue; }
                for (Class<?> owner = advisor.getClass(); owner != null; owner = owner.getSuperclass()) {
                    for (final Field member : owner.getDeclaredFields()) {
                        if (!Modifier.isStatic(member.getModifiers()) && !member.getType().isPrimitive()) {
                            final Object retainedState = value(member, advisor);
                            if (member.getName().equals("advice") && retainedState != null
                                && retainedState.getClass().isHidden() && retainedState.getClass().isSynthetic()) {
                                final boolean previous = holderFields;
                                holderFields = true;
                                try {
                                    for (final Field capture : retainedState.getClass().getDeclaredFields()) {
                                        if (!Modifier.isStatic(capture.getModifiers()) && !capture.getType().isPrimitive()) {
                                            consider(value(capture, retainedState), depth + 1);
                                        }
                                    }
                                } finally {
                                    holderFields = previous;
                                }
                            } else {
                                consider(retainedState, depth + 1);
                            }
                        }
                    }
                }
            }
        }

        void shared(final ClassLoader loader) throws ReflectiveOperationException {
            final Class<?> holder = load(SHARED, loader);
            if (holder != null && initialized(holder)) {
                consider(read(holder, null, "MAPPER"), 0);
            }
        }

        void caches(final Object mapper) throws ReflectiveOperationException {
            final boolean jackson2 = named(mapper.getClass(), JACKSON_2);
            final String prefix = jackson2 ? "com.fasterxml.jackson" : "tools.jackson";
            final Class<?> propertyName = load(prefix + ".databind.PropertyName", mapper.getClass().getClassLoader());
            // Subclasses can retain prefetched codecs outside standard fields. Never inspect or invoke them.
            if (mapper.getClass() != load(jackson2 ? JACKSON_2 : JACKSON_3, mapper.getClass().getClassLoader())
                && mapper.getClass() != load(prefix + ".databind.json.JsonMapper", mapper.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            final Object serialization = read(mapper, jackson2 ? "_serializerProvider" : "_serializationContexts");
            final Object deserialization = read(mapper, jackson2 ? "_deserializationContext" : "_deserializationContexts");
            // Custom contexts may retain root codecs independently of every mapper cache.
            // Only the exact standard implementation has established retained-state safety.
            if (serialization == null || serialization.getClass() != load(jackson2
                ? "com.fasterxml.jackson.databind.ser.DefaultSerializerProvider$Impl"
                : "tools.jackson.databind.cfg.SerializationContexts$DefaultImpl", mapper.getClass().getClassLoader())
                || deserialization == null || deserialization.getClass() != load(jackson2
                ? "com.fasterxml.jackson.databind.deser.DefaultDeserializationContext$Impl"
                : "tools.jackson.databind.cfg.DeserializationContexts$DefaultImpl", mapper.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            if (jackson2) {
                for (Class<?> owner = serialization.getClass(); owner != null; owner = owner.getSuperclass()) {
                    for (final Field member : owner.getDeclaredFields()) {
                        if (!Modifier.isStatic(member.getModifiers()) && codecState(member.getType())) {
                            codec(value(member, serialization));
                        }
                    }
                }
            }
            final Object serializerCache = read(serialization, jackson2 ? "_serializerCache" : "_cache");
            entries(read(serializerCache, "_sharedMap"));
            serializerSnapshot(serializerCache);
            entries(read(read(deserialization, "_cache"), "_cachedDeserializers"));
            entries(read(mapper, "_rootDeserializers"));
            streamFactory(read(mapper, jackson2 ? "_jsonFactory" : "_streamFactory"), mapper, prefix, jackson2);
            injectableValues(read(mapper, "_injectableValues"), prefix);
            if (jackson2) { typeFactory(read(mapper, "_typeFactory"), prefix); }
            factory(read(jackson2 ? mapper : serialization, "_serializerFactory"), prefix, true);
            factory(read(deserialization, jackson2 ? "_factory" : "_deserializerFactory"), prefix, false);
            final Object deserializationConfig = read(mapper, "_deserializationConfig");
            final Object serializationConfig = read(mapper, "_serializationConfig");
            inspectMapperConfiguration(serializationConfig, prefix, jackson2, mapper.getClass().getClassLoader());
            inspectMapperConfiguration(deserializationConfig, prefix, jackson2, mapper.getClass().getClassLoader());
        }

        void inspectMapperConfiguration(final Object configuration, final String prefix, final boolean jackson2,
            final ClassLoader loader) throws ReflectiveOperationException {
            if (configuration == null) {
                safe = false;
                return;
            }
            if (!inspectedConfigs.add(configuration)) {
                return;
            }
            final Class<?> propertyName = load(prefix + ".databind.PropertyName", loader);
            final boolean isSerialization = configuration.getClass() == load(prefix + ".databind.SerializationConfig", loader);
            final boolean isDeserialization = configuration.getClass() == load(prefix + ".databind.DeserializationConfig", loader);
            if (!isSerialization && !isDeserialization) {
                safe = false;
                return;
            }
            if (isDeserialization) {
                coercions(read(configuration, "_coercionConfigs"), prefix);
                if (jackson2) {
                    final Object nodeFactory = read(configuration, "_nodeFactory");
                    // Node factories may retain independent writers. Never construct nodes during inspection.
                    if (nodeFactory == null || nodeFactory.getClass() != load(prefix + ".databind.node.JsonNodeFactory",
                        loader)) { safe = false; }
                }
                // These extension points can retain prefetched codecs outside every mapper cache.
                // Jackson 3 moved abstract resolvers from the factory into DeserializationConfig.
                // Veto configured state without executing handlers, resolvers or their retained objects.
                if (read(configuration, "_problemHandlers") != null) { safe = false; }
                if (!jackson2) {
                    final Object[] resolvers = (Object[]) read(configuration, "_abstractTypeResolvers");
                    if (resolvers != null && resolvers.length != 0) { safe = false; }
                }
            }
            if (isSerialization) {
                // Filter callbacks may own prebuilt codecs outside mapper caches. Never invoke filters.
                if (read(configuration, "_filterProvider") != null) { safe = false; }
                // Pretty printers can also retain independent writers. Never instantiate or execute them.
                prettyPrinter(read(configuration, "_defaultPrettyPrinter"), prefix, jackson2);
                // Jackson 3.2+ generator initializers are arbitrary callbacks invoked during serialization.
                final Field generatorInitializer = !jackson2
                    ? field(configuration.getClass(), "_generatorInitializer") : null;
                if (generatorInitializer != null && value(generatorInitializer, configuration) != null) {
                    safe = false;
                }
            }
            final Object datatypeFeatures = read(configuration, "_datatypeFeatures");
            if (datatypeFeatures == null || datatypeFeatures.getClass() != load(prefix + ".databind.cfg.DatatypeFeatures",
                loader)) { safe = false; }
            // Root-name subclasses can retain writers through simpleAsEncoded(). Never invoke them.
            rootName(read(configuration, "_rootName"), propertyName);
            final Object activeView = read(configuration, "_view");
            if (activeView instanceof Class<?> viewClass) {
                cachedClass(viewClass);
            } else if (activeView != null) {
                safe = false;
            }
            contextAttributes(read(configuration, "_attributes"), prefix);
            final Object base = read(configuration, "_base");
            if (!jackson2) {
                // Jackson 3 stores _nodeFactory and _cacheProvider on BaseSettings shared by both configs.
                final Object nodeFactory = read(base, "_nodeFactory");
                if (nodeFactory == null || nodeFactory.getClass() != load(prefix + ".databind.node.JsonNodeFactory",
                    loader)) { safe = false; }
                final Object cacheProvider = read(base, "_cacheProvider");
                if (cacheProvider != null && (cacheProvider.getClass() != load(prefix + ".databind.cfg.DefaultCacheProvider",
                    loader) || !scalarState(cacheProvider))) { safe = false; }
                final Object ctorDetector = read(base, "_ctorDetector");
                if (ctorDetector != null && ctorDetector.getClass() != load(prefix + ".databind.cfg.ConstructorDetector",
                    loader)) { safe = false; }
            }
            formatOverrides(read(configuration, "_configOverrides"), prefix, jackson2, base.getClass());
            // Custom visibility checkers can retain writers outside every inspected cache.
            final Object visibility = read(read(configuration, "_configOverrides"), "_visibilityChecker");
            if (visibility == null || visibility.getClass() != load(prefix + ".databind.introspect.VisibilityChecker"
                + (jackson2 ? "$Std" : ""), loader)) { safe = false; }
            typeFactory(read(jackson2 ? read(configuration, "_base") : configuration, "_typeFactory"), prefix);
            handlerInstantiator(read(base, "_handlerInstantiator"), jackson2);
            timeZone(read(base, "_timeZone"), base.getClass());
            // Custom date formats can retain prefetched writers. Never execute or clone them.
            final Object dateFormat = read(base, "_dateFormat");
            if (dateFormat != null) {
                if (dateFormat.getClass() != load(prefix + ".databind.util.StdDateFormat",
                    loader)) { safe = false; }
                else { timeZone(read(dateFormat, "_timezone"), dateFormat.getClass()); }
            }
            // Naming callbacks can depend on changed classes absent from cached DTO signatures.
            // No custom naming execution or opaque retained-state traversal can prove safety here.
            if (read(base, "_propertyNamingStrategy") != null) { safe = false; }
            enumNaming(read(base, "_enumNamingStrategy"), prefix);
            final Object classIntrospector = read(jackson2 ? read(configuration, "_base") : configuration,
                "_classIntrospector");
            // Custom introspectors can cache bean descriptions independently of every codec cache.
            // Read the configured instance, never invoke custom introspection or clear unknown state.
            if (classIntrospector == null || classIntrospector.getClass() != load((jackson2
                ? "com.fasterxml.jackson" : "tools.jackson") + ".databind.introspect.BasicClassIntrospector",
                loader)) {
                safe = false;
            }
            annotationIntrospector(invoke(configuration, "getAnnotationIntrospector"),
                jackson2 ? "com.fasterxml.jackson" : "tools.jackson");
            final Object naming = invoke(configuration, "getAccessorNaming");
            final Class<?> defaultNaming = load((jackson2 ? "com.fasterxml.jackson" : "tools.jackson")
                + ".databind.introspect.DefaultAccessorNamingStrategy$Provider", loader);
            if (naming == null || naming.getClass() != defaultNaming) {
                safe = false;
            } else {
                // A customized Provider keeps the default class, so check its configuration too.
                final Object defaults = defaultNaming.getConstructor().newInstance();
                for (final Field setting : defaultNaming.getDeclaredFields()) {
                    if (!Modifier.isStatic(setting.getModifiers())
                        && !Objects.equals(value(setting, defaults), value(setting, naming))) {
                        safe = false;
                    }
                }
            }
            // Custom subtype resolvers can retain independent writers even with empty codec caches.
            final Object subtypeResolver = read(configuration, "_subtypeResolver");
            if (subtypeResolver == null || subtypeResolver.getClass() != load(prefix
                + ".databind.jsontype.impl.StdSubtypeResolver", loader)) { safe = false; }
            if (!jackson2) {
                final Object provider = read(configuration, "_typeResolverProvider");
                if (provider == null || provider.getClass() != load(prefix + ".databind.jsontype.TypeResolverProvider",
                    loader)) { safe = false; }
            }
            // Validators also govern annotation-based typing when default typing is disabled.
            // Only these exact stateless implementations prove no independently retained writer.
            final Object validator = read(base, "_typeValidator");
            if (validator == null || validator.getClass() != load(prefix
                + ".databind.jsontype.impl.LaissezFaireSubTypeValidator", loader)
                && validator.getClass() != load(prefix + ".databind.jsontype.DefaultBaseTypeLimitingValidator",
                    loader)) { safe = false; }
            // A default typer can select runtime subtypes absent from the declared property graph.
            final Class<?> javaType = load((jackson2 ? "com.fasterxml.jackson" : "tools.jackson")
                + ".databind.JavaType", loader);
            if (configuration.getClass().getMethod("getDefaultTyper", javaType)
                .invoke(configuration, new Object[] {null}) != null) {
                safe = false;
            }
            // Lookup subclasses can retain independent writers even with an empty inherited cache.
            // Establish the exact implementation before reading its cache; never invoke lookup methods.
            final Object rootNames = read(configuration, "_rootNames");
            if (rootNames == null || rootNames.getClass() != load(prefix + ".databind.util.RootNameLookup",
                loader)) { safe = false; }
            else { entries(read(rootNames, "_rootNames"), propertyName); }
            mixIns(read(configuration, "_mixIns"), prefix);
        }

        void formatOverrides(final Object overrides, final String prefix, final boolean jackson2, final Class<?> base)
            throws ReflectiveOperationException {
            if (overrides == null || overrides.getClass() != load(prefix + ".databind.cfg.ConfigOverrides",
                base.getClassLoader())) {
                safe = false;
                return;
            }
            if (!jackson2) { format(read(overrides, "_defaultFormat"), base); }
            inclusion(read(overrides, "_defaultInclusion"), base);
            setter(read(overrides, jackson2 ? "_defaultSetterInfo" : "_defaultNullHandling"), base);
            final Object values = read(overrides, "_overrides");
            if (values == null) { return; }
            // Only the exact standard container and overrides are safe to read without callbacks.
            if (values.getClass() != java.util.HashMap.class || ((Map<?, ?>) values).size() > 10000) {
                safe = false;
                return;
            }
            for (final Object override : ((Map<?, ?>) values).values()) {
                if (override == null || override.getClass() != load(prefix + ".databind.cfg.MutableConfigOverride",
                    base.getClassLoader())) { safe = false; }
                else {
                    format(read(override, "_format"), base);
                    inclusion(read(override, "_include"), base);
                    inclusion(read(override, "_includeAsProperty"), base);
                    setter(read(override, jackson2 ? "_setterInfo" : "_nullHandling"), base);
                    // Even exact JsonIgnoreProperties.Value retains its supplied Set without copying.
                    // No ignorals implementation has established callback-free retained state here.
                    if (read(override, "_ignorals") != null) { safe = false; }
                }
            }
        }

        void setter(final Object setter, final Class<?> base) {
            // JsonSetter.Value is extensible and may retain independent writers. Never merge or invoke it.
            if (setter != null && setter.getClass() != load("com.fasterxml.jackson.annotation.JsonSetter$Value",
                base.getClassLoader())) { safe = false; }
        }

        void inclusion(final Object inclusion, final Class<?> base) throws ReflectiveOperationException {
            // JsonInclude.Value is extensible. Do not invoke accessors, merging or equals().
            if (inclusion == null) { return; }
            if (inclusion.getClass() != load("com.fasterxml.jackson.annotation.JsonInclude$Value", base.getClassLoader())) {
                safe = false;
                return;
            }
            // Even the exact value can select application filters before any property codec exists.
            // Such callbacks can retain independent writers. Never instantiate or execute them.
            if (read(inclusion, "_valueFilter") != null || read(inclusion, "_contentFilter") != null) { safe = false; }
        }

        void format(final Object format, final Class<?> base) throws ReflectiveOperationException {
            if (format == null) { return; }
            if (format.getClass() != load("com.fasterxml.jackson.annotation.JsonFormat$Value", base.getClassLoader())) {
                safe = false;
                return;
            }
            // getTimeZone() can initialize state or execute a custom zone. Read the retained field only.
            timeZone(read(format, "_timezone"), base);
        }

        void timeZone(final Object zone, final Class<?> owner) throws ReflectiveOperationException {
            // Exact standard zones have no application callbacks; never call equals, clone or getOffset.
            if (zone != null && zone.getClass() != read(owner, null, "DEFAULT_TIMEZONE").getClass()) { safe = false; }
        }

        void streamFactory(final Object factory, final Object mapper, final String prefix, final boolean jackson2)
            throws ReflectiveOperationException {
            if (factory == null || factory.getClass() != load(prefix + (jackson2
                ? ".core.JsonFactory" : ".core.json.JsonFactory"), factory.getClass().getClassLoader())
                && (!jackson2 || factory.getClass() != load("com.fasterxml.jackson.databind.MappingJsonFactory",
                    factory.getClass().getClassLoader()))) {
                safe = false;
                return;
            }
            if (jackson2) {
                final Object codec = read(factory, "_objectCodec");
                if (codec != null && codec != mapper) { safe = false; }
            }
            // Exact factories still retain callbacks independently of mapper codec caches.
            // Only known empty containers are safe; never invoke opaque lists or their decorators.
            final Object decorators = read(factory, "_generatorDecorators");
            if (decorators != null && (decorators.getClass() != java.util.ArrayList.class
                && decorators.getClass() != Collections.emptyList().getClass()
                && decorators.getClass() != List.of().getClass() || !((List<?>) decorators).isEmpty())) {
                safe = false;
            }
            for (final String member : List.of("_characterEscapes", "_inputDecorator", "_outputDecorator")) {
                if (read(factory, member) != null) { safe = false; }
            }
            // Custom pools and custom pooled recyclers can retain independent writers.
            // Read fields only; never acquire, release or query the pool or its contents.
            recyclerPool(read(factory, "_recyclerPool"), prefix, jackson2, factory.getClass().getClassLoader());
            final Object root = read(factory, "_rootValueSeparator");
            if (root != null && root.getClass() != load(prefix + ".core.io.SerializedString",
                factory.getClass().getClassLoader())) { safe = false; }
            // Exact factories can retain custom constraints with independent writers. Never validate.
            for (final String kind : List.of("Read", "Write")) {
                final Object constraints = read(factory, "_stream" + kind + "Constraints");
                if (constraints == null || constraints.getClass() != load(prefix + ".core.Stream" + kind + "Constraints",
                    factory.getClass().getClassLoader())) { safe = false; }
            }
            errorReport(read(factory, "_errorReportConfiguration"), prefix, factory.getClass().getClassLoader());
        }

        void recyclerPool(final Object pool, final String prefix, final boolean jackson2, final ClassLoader loader)
            throws ReflectiveOperationException {
            if (pool != null && pool.getClass() != load(prefix + ".core.util.JsonRecyclerPools$"
                + (jackson2 ? "ThreadLocalPool" : "ConcurrentDequePool"), loader)) {
                safe = false;
            } else if (pool != null && !jackson2) {
                final Object contents = read(pool, "pool");
                if (contents == null || contents.getClass() != java.util.concurrent.ConcurrentLinkedDeque.class) {
                    safe = false;
                } else {
                    final Set<Object> nodes = Collections.newSetFromMap(new IdentityHashMap<>());
                    Object node = concurrentDequeHead(contents);
                    while (node != null) {
                        if (!nodes.add(node) || nodes.size() > 10000) { safe = false; break; }
                        final Object recycler = read(node, "item");
                        if (recycler != null) {
                            final Object owner = bufferRecyclerPool(recycler, prefix, loader);
                            if (!safe || (owner != null && owner != pool)) { safe = false; break; }
                        }
                        node = read(node, "next");
                    }
                }
            }
        }

        Object bufferRecyclerPool(final Object recycler, final String prefix, final ClassLoader loader)
            throws ReflectiveOperationException {
            final Class<?> expected = load(prefix + ".core.util.BufferRecycler", loader);
            if (expected == null || recycler.getClass() != expected) {
                safe = false;
                return null;
            }
            // Jackson 2.x and 3.0-3.2 store the owning pool in `_pool`.
            if (field(expected, "_pool") != null) {
                return read(expected, recycler, "_pool");
            }
            // Jackson Core 3.3.1+ stores pooled state in `_slots[_poolSlot]`.
            if (field(expected, "_slots") != null && field(expected, "_poolSlot") != null) {
                final Object slotsObj = read(expected, recycler, "_slots");
                final Object slotObj = read(expected, recycler, "_poolSlot");
                if (slotsObj == null || slotsObj.getClass() != Object[].class || !(slotObj instanceof Integer slot)) {
                    safe = false;
                    return null;
                }
                final Object[] slots = (Object[]) slotsObj;
                if (slot < 0 || slot >= slots.length) {
                    safe = false;
                    return null;
                }
                return slots[slot];
            }
            safe = false;
            return null;
        }

        void errorReport(final Object errorReport, final String prefix, final ClassLoader loader) {
            if (errorReport == null || errorReport.getClass() != load(prefix + ".core.ErrorReportConfiguration",
                loader)) { safe = false; }
        }

        void enumNaming(final Object naming, final String prefix) {
            if (naming == null) { return; }
            // Exact intrinsic implementations retain only a NamingStrategyImpls enum, not user state.
            for (final String standard : List.of("LowerCamelCaseStrategy", "UpperCamelCaseStrategy", "SnakeCaseStrategy",
                "UpperSnakeCaseStrategy", "LowerCaseStrategy", "KebabCaseStrategy", "LowerDotCaseStrategy")) {
                if (naming.getClass() == load(prefix + ".databind.EnumNamingStrategies$" + standard,
                    naming.getClass().getClassLoader())) { return; }
            }
            safe = false;
        }

        void prettyPrinter(final Object printer, final String prefix, final boolean jackson2)
            throws ReflectiveOperationException {
            if (printer == null) { return; }
            final ClassLoader loader = printer.getClass().getClassLoader();
            if (printer.getClass() != load(prefix + ".core.util.DefaultPrettyPrinter", loader)) {
                safe = false;
                return;
            }
            // Exact printers still retain pluggable indenters and separators. Never invoke them.
            for (final String member : List.of("_objectIndenter", "_arrayIndenter")) {
                final Object indenter = read(printer, member);
                if (indenter != null && indenter.getClass() != load(prefix + ".core.util.DefaultIndenter", loader)
                    && indenter.getClass() != load(prefix + ".core.util.DefaultPrettyPrinter$NopIndenter", loader)
                    && indenter.getClass() != load(prefix + ".core.util.DefaultPrettyPrinter$FixedSpaceIndenter", loader)) {
                    safe = false;
                }
            }
            final Object root = read(printer, jackson2 ? "_rootSeparator" : "_rootValueSeparator");
            if (root != null && root.getClass() != load(prefix + ".core.io.SerializedString", loader)) { safe = false; }
            final Object separators = read(printer, "_separators");
            if (separators != null && separators.getClass() != load(prefix + ".core.util.Separators", loader)) { safe = false; }
        }

        void contextAttributes(final Object attributes, final String prefix) throws ReflectiveOperationException {
            if (attributes == null) { return; }
            if (attributes.getClass() != load(prefix + ".databind.cfg.ContextAttributes$Impl",
                attributes.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            // Keys as well as values can retain codecs. Only established empty maps are safe.
            for (final String member : List.of("_shared", "_nonShared")) {
                final Object values = read(attributes, member);
                if (values != null && (values.getClass() != java.util.HashMap.class
                    && values.getClass() != Collections.emptyMap().getClass()
                    && values.getClass() != Map.of().getClass() || !((Map<?, ?>) values).isEmpty())) {
                    safe = false;
                }
            }
        }

        void injectableValues(final Object injectables, final String prefix) throws ReflectiveOperationException {
            if (injectables == null) { return; }
            final ClassLoader loader = injectables.getClass().getClassLoader();
            if (prefix.equals("tools.jackson") && injectables.getClass() == load(prefix
                + ".databind.InjectableValues$Empty", loader)
                && injectables == read(injectables.getClass(), null, "INSTANCE")) {
                return;
            }
            // Even Std can retain arbitrary opaque objects, including prefetched readers, outside caches.
            // Only an exact standard empty container establishes safety without executing injection code.
            if (injectables.getClass() != load(prefix + ".databind.InjectableValues$Std", loader)) {
                safe = false;
                return;
            }
            final Object values = read(injectables, "_values");
            if (values == null || values.getClass() != java.util.HashMap.class || !((Map<?, ?>) values).isEmpty()) {
                safe = false;
            }
        }

        void moduleMixIns(final Object mappings, final ClassLoader loader) throws ReflectiveOperationException {
            if (mappings == null) { return; }
            // SimpleModule stores Class keys, unlike the mapper resolver's ClassKey keys.
            // Establish the exact callback-free map before reading its bounded registration state.
            if (mappings.getClass() != java.util.HashMap.class || ((Map<?, ?>) mappings).size() > 1) {
                safe = false;
                return;
            }
            for (final var entry : ((Map<?, ?>) mappings).entrySet()) {
                if (!(entry.getKey() instanceof Class<?> target)
                    || target != load("org.springframework.http.ProblemDetail", loader)
                    || !(entry.getValue() instanceof Class<?> mixIn)
                    || mixIn != load("org.springframework.http.converter.json.ProblemDetailJacksonMixin", loader)) {
                    safe = false;
                } else {
                    cachedClass(target);
                    cachedClass(mixIn);
                }
            }
        }

        void mixIns(final Object initial, final String prefix) throws ReflectiveOperationException {
            final Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            Object resolver = initial;
            while (resolver != null) {
                if (!visited.add(resolver) || visited.size() > 2000) {
                    throw new IllegalStateException("Cyclic or excessive Jackson mix-in resolver graph");
                }
                if (resolver.getClass() != load(prefix + (prefix.equals("com.fasterxml.jackson")
                    ? ".databind.introspect.SimpleMixInResolver" : ".databind.introspect.MixInHandler"),
                    resolver.getClass().getClassLoader())) {
                    safe = false;
                    return;
                }
                // Never call resolution: custom overrides can initialize beans even when they return null.
                final Object mappings = read(resolver, "_localMixIns");
                if (mappings != null) {
                    if (mappings.getClass() != java.util.HashMap.class || ((Map<?, ?>) mappings).size() > 1) {
                        safe = false;
                    } else if (!((Map<?, ?>) mappings).isEmpty()) {
                        // Spring's default JSON converters register only this exact framework pair.
                        // Every other registration still vetoes, without invoking mix-in resolution.
                        final var entry = ((Map<?, ?>) mappings).entrySet().iterator().next();
                        final Object key = entry.getKey();
                        final ClassLoader loader = resolver.getClass().getClassLoader();
                        if (key == null || !standardJacksonType(key.getClass(), ".type.ClassKey")
                            || !(read(key, "_class") instanceof Class<?> target)
                            || target != load("org.springframework.http.ProblemDetail", loader)
                            || !(entry.getValue() instanceof Class<?> mixIn)
                            || mixIn != load("org.springframework.http.converter.json.ProblemDetailJacksonMixin", loader)) {
                            safe = false;
                        } else {
                            cachedClass(target);
                            cachedClass(mixIn);
                        }
                    }
                }
                resolver = read(resolver, "_overrides");
            }
        }

        void handlerInstantiator(final Object handler, final boolean jackson2) throws ReflectiveOperationException {
            if (handler == null) { return; }
            final Class<?> standard = load(jackson2
                ? "org.springframework.http.converter.json.SpringHandlerInstantiator"
                : "org.springframework.boot.jackson.autoconfigure.SpringBeanHandlerInstantiator", handler.getClass().getClassLoader());
            if (handler.getClass() != standard) { safe = false; return; }
            // The field declaration alone says nothing about a factory's retained handlers.
            // Require the same factory identity whose live singletons this inspection verifies.
            boolean foundFactory = false;
            for (Class<?> owner = standard; owner != null; owner = owner.getSuperclass()) {
                for (final Field member : owner.getDeclaredFields()) {
                    if (!Modifier.isStatic(member.getModifiers())) {
                        if (owner != standard || !member.getName().equals("beanFactory") || !member.getType().getName()
                            .equals("org.springframework.beans.factory.config.AutowireCapableBeanFactory")) {
                            safe = false;
                        } else {
                            foundFactory = true;
                            handlerFactories.add(value(member, handler));
                        }
                    }
                }
            }
            if (!foundFactory) { safe = false; }
        }

        void typeFactory(final Object factory, final String prefix) throws ReflectiveOperationException {
            // Type modifiers can attach retained codecs as JavaType handlers outside codec caches.
            // Unknown factories may do the same. Never construct types or execute modifiers here.
            if (factory == null || factory.getClass() != load(prefix + ".databind.type.TypeFactory",
                factory.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            final Object[] modifiers = (Object[]) read(factory, "_modifiers");
            if (modifiers != null) {
                for (final Object modifier : modifiers) {
                    if (!prefix.equals("com.fasterxml.jackson") || modifier == null || modifier.getClass() != load(
                        "com.fasterxml.jackson.datatype.jdk8.Jdk8TypeModifier", factory.getClass().getClassLoader())
                        || !scalarState(modifier)) { safe = false; }
                }
            }
            if (!typeFactories.add(factory)) { return; }
            final Object cache = read(factory, "_typeCache");
            if (cache == null || cache.getClass() != load(prefix + (prefix.equals("com.fasterxml.jackson")
                ? ".databind.util.LRUMap" : ".databind.util.SimpleLookupCache"), factory.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            // Type metadata alone is harmless, but handlers can outlive all mapper codec caches.
            final Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            final BiConsumer<Object, Object> entry = (key, type) -> {
                try {
                    codecFreeTypeState(key, visited);
                    codecFreeTypeState(Objects.requireNonNull(type, "cached JavaType"), visited);
                } catch (final ReflectiveOperationException failure) {
                    throw new IllegalStateException("Cannot inspect Jackson type cache", failure);
                }
            };
            cache.getClass().getMethod("contents", BiConsumer.class).invoke(cache, entry);
        }

        void codecFreeTypeState(final Object initial, final Set<Object> visited) throws ReflectiveOperationException {
            final var pending = new ArrayDeque<Object>();
            pending.add(initial);
            while (!pending.isEmpty()) {
                final Object current = pending.removeFirst();
                if (!visited.add(current)) { continue; }
                if (visited.size() > 10000) { throw new IllegalStateException("Jackson type cache bound exceeded"); }
                if (current instanceof Class<?> || current instanceof String) { continue; }
                if (current instanceof Object[] array) {
                    for (final Object element : array) {
                        if (element != null) { pending.add(element); }
                    }
                    continue;
                }
                final Class<?> type = current.getClass();
                if (!standardJavaType(current) && !standardJacksonType(type, ".type.ResolvedRecursiveType")
                    && !standardJacksonType(type, ".type.TypeBindings")
                    && !standardJacksonType(type, ".type.TypeBindings$AsKey")) {
                    safe = false;
                    continue;
                }
                // Exact layouts only: no JavaType queries, handler execution or key methods.
                for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
                    for (final Field member : owner.getDeclaredFields()) {
                        if (Modifier.isStatic(member.getModifiers()) || member.getType().isPrimitive()) { continue; }
                        final Object retained = value(member, current);
                        if (retained == null) { continue; }
                        if (member.getName().equals("_valueHandler") || member.getName().equals("_typeHandler")) {
                            safe = false;
                        } else { pending.add(retained); }
                    }
                }
            }
        }

        void factory(final Object factory, final String prefix, final boolean serialization)
            throws ReflectiveOperationException {
            if (factory == null || factory.getClass() != load(prefix + (serialization
                ? ".databind.ser.BeanSerializerFactory" : ".databind.deser.BeanDeserializerFactory"),
                factory.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            final Object config = read(factory, "_factoryConfig");
            if (config == null || config.getClass() != load(prefix + ".databind.cfg."
                + (serialization ? "SerializerFactoryConfig" : "DeserializerFactoryConfig"), factory.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            for (final Object modifier : (Object[]) read(config, "_modifiers")) {
                // Java-time's stock modifiers retain only a boolean. Unknown/subclassed modifiers veto.
                if (!prefix.equals("com.fasterxml.jackson") || modifier == null || modifier.getClass() != load(
                    "com.fasterxml.jackson.datatype.jsr310." + (serialization
                        ? "ser.JavaTimeSerializerModifier" : "deser.JavaTimeDeserializerModifier"), factory.getClass().getClassLoader())
                    || !scalarState(modifier)) { safe = false; }
            }
            if (serialization && prefix.equals("tools.jackson")) {
                // Jackson 3 retains default null codecs in factory configuration, outside shared caches.
                codec(read(config, "_nullValueSerializer"));
                codec(read(config, "_nullKeySerializer"));
            }
            // Registrations outlive codec caches, and even StdValueInstantiator can hold an old
            // creator table with no entry for a newly added constructor. Do not execute providers.
            if (!serialization) {
                // Jackson 2 resolvers can retain collection content handlers after cache eviction.
                // No resolver implementation is established read-only here; never invoke resolution.
                if (prefix.equals("com.fasterxml.jackson")
                    && ((Object[]) read(config, "_abstractTypeResolvers")).length != 0) {
                    safe = false;
                }
                for (final Object provider : (Object[]) read(config, "_valueInstantiators")) {
                    final ClassLoader loader = factory.getClass().getClassLoader();
                    if (prefix.equals("com.fasterxml.jackson") && provider != null && provider.getClass() == load(
                        "com.fasterxml.jackson.datatype.jsr310.JavaTimeModule$1", loader)) {
                        if (!emptyJavaTimeModule(read(provider, "this$0"))) { safe = false; }
                        continue;
                    }
                    final Class<?> intrinsic = load("tools.jackson.databind.ext.javatime.JavaTimeInitializer$1", loader);
                    final Class<?> initializer = load("tools.jackson.databind.ext.javatime.JavaTimeInitializer", loader);
                    // Jackson 3's built-in ZoneId provider is stateless: it only discovers JDK creators
                    // on demand, retaining no constructor/factory metadata between deserializers.
                    if (provider == null || provider.getClass() != intrinsic
                        || read(provider, "this$0") != read(initializer, null, "INSTANCE")) {
                        safe = false;
                    }
                }
            }
            for (final String member : serialization ? List.of("_additionalSerializers", "_additionalKeySerializers")
                : List.of("_additionalDeserializers", "_additionalKeyDeserializers")) {
                final boolean keys = member.equals("_additionalKeyDeserializers");
                for (final Object registrations : (Object[]) read(config, member)) {
                    if (prefix.equals("com.fasterxml.jackson") && registrations != null) {
                        final ClassLoader loader = factory.getClass().getClassLoader();
                        if (registrations.getClass() == load("com.fasterxml.jackson.datatype.jdk8."
                            + (serialization ? "Jdk8Serializers" : "Jdk8Deserializers"), loader)) {
                            if (!scalarState(registrations)) { safe = false; }
                            continue;
                        }
                    }
                    // Exact default key providers retain no instance state, unlike registered key codecs.
                    if (keys && registrations != null && registrations.getClass() == load(prefix
                        + (prefix.equals("com.fasterxml.jackson") ? ".databind.deser.std.StdKeyDeserializers"
                            : ".databind.deser.jdk.JDKKeyDeserializers"), factory.getClass().getClassLoader())) {
                        continue;
                    }
                    final boolean javaTimeSerializers = registrations != null && prefix.equals("com.fasterxml.jackson")
                        && serialization && registrations.getClass() == load(
                            "com.fasterxml.jackson.datatype.jsr310.JavaTimeModule$JavaTimeSerializers", factory.getClass().getClassLoader());
                    if (javaTimeSerializers && !emptyJavaTimeModule(read(registrations, "this$0"))) { safe = false; }
                    if (registrations == null || !javaTimeSerializers && registrations.getClass() != load(prefix + (serialization
                        ? ".databind.module.SimpleSerializers" : keys ? ".databind.module.SimpleKeyDeserializers"
                            : ".databind.module.SimpleDeserializers"),
                        factory.getClass().getClassLoader())) {
                        safe = false;
                        continue;
                    }
                    for (final String mappings : serialization ? List.of("_classMappings", "_interfaceMappings")
                        : List.of("_classMappings")) {
                        final Map<?, ?> registered = (Map<?, ?>) read(registrations, mappings);
                        if (registered == null) { continue; }
                        if (registered.getClass() != java.util.HashMap.class) { safe = false; continue; }
                        for (final var entry : registered.entrySet()) {
                            final Class<?> type = (Class<?>) read(entry.getKey(), "_class");
                            final Object codec = Objects.requireNonNull(entry.getValue(), "registered codec");
                            if (keys) {
                                // Only intrinsic java.time singletons establish key state without invoking providers.
                                final Class<?> intrinsic = type.getClassLoader() == null && type.getName().startsWith("java.time.")
                                    ? load((prefix.equals("com.fasterxml.jackson") ? "com.fasterxml.jackson.datatype.jsr310"
                                        : "tools.jackson.databind.ext.javatime") + ".deser.key." + type.getSimpleName()
                                        + "KeyDeserializer", factory.getClass().getClassLoader()) : null;
                                if (codec.getClass() != intrinsic || codec != read(intrinsic, null, "INSTANCE")) { safe = false; }
                                continue;
                            }
                            // Only established intrinsic state is exempt, not arbitrary java.time formatters.
                            if (intrinsicTimeCodec(type, codec, prefix, serialization,
                                member.equals("_additionalKeySerializers"))) {
                                cachedClass(type);
                                continue;
                            }
                            cachedType(entry.getKey(), 0);
                            codec(codec, true);
                        }
                    }
                }
            }
        }

        boolean scalarState(final Object instance) {
            for (Class<?> owner = instance.getClass(); owner != null; owner = owner.getSuperclass()) {
                for (final Field member : owner.getDeclaredFields()) {
                    if (!Modifier.isStatic(member.getModifiers()) && !member.getType().isPrimitive()) { return false; }
                }
            }
            return true;
        }

        boolean emptyJavaTimeModule(final Object module) throws ReflectiveOperationException {
            if (module == null || module.getClass() != load("com.fasterxml.jackson.datatype.jsr310.JavaTimeModule",
                module.getClass().getClassLoader())) { return false; }
            for (final String member : List.of("_serializers", "_deserializers", "_keySerializers", "_keyDeserializers",
                "_abstractTypes", "_valueInstantiators", "_serializerModifier", "_deserializerModifier", "_mixins",
                "_subtypes", "_namingStrategy")) {
                if (read(module, member) != null) { return false; }
            }
            final Object features = read(module, "_features");
            return features != null && features.getClass() == load("com.fasterxml.jackson.core.util.JacksonFeatureSet",
                module.getClass().getClassLoader()) && scalarState(features);
        }

        boolean intrinsicTimeCodec(final Class<?> type, final Object codec, final String prefix,
            final boolean serialization, final boolean key) throws ReflectiveOperationException {
            if (type.getClassLoader() != null || !type.getName().startsWith("java.time.")) { return false; }
            final ClassLoader loader = codec.getClass().getClassLoader();
            final String base = prefix.equals("com.fasterxml.jackson") ? "com.fasterxml.jackson.datatype.jsr310"
                : "tools.jackson.databind.ext.javatime";
            final String name = type.getSimpleName();
            if (key) {
                final Class<?> standard = load(base + ".ser.key." + name + "KeySerializer", loader);
                return codec.getClass() == standard && codec == read(standard, null, "INSTANCE");
            }
            if (serialization && ((name.equals("Period") || name.equals("ZoneOffset"))
                && codec.getClass() == load(prefix + ".databind.ser.std.ToStringSerializer", loader)
                || name.equals("ZoneId") && codec.getClass() == load(base + ".ser.ZoneIdSerializer", loader))) {
                // These exact implementations retain only the represented bootstrap class.
                return read(codec, "_handledType") == type;
            }
            final String kind;
            final String singleton;
            if (!serialization && List.of("Instant", "OffsetDateTime", "ZonedDateTime").contains(name)) {
                kind = "InstantDeserializer";
                singleton = switch (name) {
                    case "Instant" -> "INSTANT";
                    case "OffsetDateTime" -> "OFFSET_DATE_TIME";
                    default -> "ZONED_DATE_TIME";
                };
            } else if (!serialization && List.of("Period", "ZoneId", "ZoneOffset").contains(name)) {
                kind = "JSR310StringParsableDeserializer";
                singleton = switch (name) {
                    case "Period" -> "PERIOD";
                    case "ZoneId" -> "ZONE_ID";
                    default -> "ZONE_OFFSET";
                };
            } else {
                kind = name + (serialization ? "Serializer" : "Deserializer");
                singleton = "INSTANCE";
            }
            final Class<?> standard = load(base + (serialization ? ".ser." : ".deser.") + kind, loader);
            if (codec.getClass() != standard) { return false; }
            final Object intrinsic = read(standard, null, singleton);
            // Compare fields passively. In particular, an opaque formatter/function must be the
            // very same intrinsic instance, never merely an exact JDK formatter class or equal().
            for (Class<?> owner = standard; owner != null; owner = owner.getSuperclass()) {
                for (final Field member : owner.getDeclaredFields()) {
                    if (Modifier.isStatic(member.getModifiers())) { continue; }
                    final Object actual = value(member, codec);
                    final Object expected = value(member, intrinsic);
                    if (member.getType().isPrimitive() ? !Objects.equals(actual, expected) : actual != expected) { return false; }
                }
            }
            return true;
        }

        void coercions(final Object config, final String prefix) throws ReflectiveOperationException {
            if (config == null || config.getClass() != load(prefix + ".databind.cfg.CoercionConfigs",
                config.getClass().getClassLoader())) { safe = false; return; }
            coercion(read(config, "_defaultCoercions"), prefix);
            final Object[] types = (Object[]) read(config, "_perTypeCoercions");
            if (types != null) {
                for (final Object type : types) { if (type != null) { coercion(type, prefix); } }
            }
            final Object classes = read(config, "_perClassCoercions");
            if (classes != null) {
                if (classes.getClass() != java.util.HashMap.class) { safe = false; return; }
                for (final Object entry : ((Map<?, ?>) classes).values()) { coercion(entry, prefix); }
            }
        }

        void coercion(final Object config, final String prefix) {
            // Exact mutable configs retain only Boolean and CoercionAction[] state. Never call findAction.
            if (config == null || config.getClass() != load(prefix + ".databind.cfg.MutableCoercionConfig",
                config.getClass().getClassLoader())) { safe = false; }
        }

        void annotationIntrospector(final Object initial, final String prefix) throws ReflectiveOperationException {
            final var pending = new ArrayDeque<Object>();
            pending.add(Objects.requireNonNull(initial, "Jackson annotation introspector"));
            int inspected = 0;
            while (!pending.isEmpty()) {
                final Object current = pending.removeFirst();
                if (++inspected > 2000) {
                    throw new IllegalStateException("Jackson annotation introspector bound exceeded");
                }
                final ClassLoader loader = current.getClass().getClassLoader();
                if (current.getClass() == load(prefix + ".databind.introspect.AnnotationIntrospectorPair", loader)) {
                    // Read only exact default pairs, without invoking potentially customized introspection.
                    pending.add(Objects.requireNonNull(read(current, "_primary"), "primary introspector"));
                    pending.add(Objects.requireNonNull(read(current, "_secondary"), "secondary introspector"));
                } else if (prefix.equals("com.fasterxml.jackson") && current.getClass() == load(
                    "com.fasterxml.jackson.module.paramnames.ParameterNamesAnnotationIntrospector", loader)) {
                    final Object extractor = read(current, "parameterExtractor");
                    final Object binding = read(current, "creatorBinding");
                    if (extractor == null || extractor.getClass() != load("com.fasterxml.jackson.module.paramnames.ParameterExtractor", loader)
                        || !scalarState(extractor) || binding != null && binding.getClass() != load(
                            "com.fasterxml.jackson.annotation.JsonCreator$Mode", loader)) { safe = false; }
                } else if (current.getClass() != load(prefix + ".databind.introspect.JacksonAnnotationIntrospector", loader)) {
                    safe = false;
                }
            }
        }

        void serializerSnapshot(final Object cache) throws ReflectiveOperationException {
            // Shared-cache expiry does not invalidate the retained immutable lookup snapshot.
            final Object snapshot = ((AtomicReference<?>) read(cache, "_readOnlyMap")).get();
            if (snapshot == null) { return; }
            final String type = cache.getClass().getPackageName() + ".impl.ReadOnlyClassToSerializerMap";
            if (snapshot.getClass() != load(type, cache.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            final Set<Object> buckets = Collections.newSetFromMap(new IdentityHashMap<>());
            for (final Object head : (Object[]) read(snapshot, "_buckets")) {
                for (Object bucket = head; bucket != null; bucket = read(bucket, "next")) {
                    if (!buckets.add(bucket) || buckets.size() > 10000) {
                        throw new IllegalStateException("Cyclic or excessive Jackson serializer snapshot");
                    }
                    cachedType(read(bucket, "_class"), 0);
                    cachedType(read(bucket, "_type"), 0);
                    codec(read(bucket, "value"));
                }
            }
        }

        void entries(final Object cache) throws ReflectiveOperationException {
            entries(cache, null);
        }

        void rootName(final Object name, final Class<?> propertyName) {
            if (name != null && name.getClass() != propertyName) { safe = false; }
        }

        void entries(final Object cache, final Class<?> rootNameType) throws ReflectiveOperationException {
            // CacheProvider can supply application-controlled contents()/forEach() implementations.
            // Establish the exact passive implementation before executing any traversal method.
            if (cache == null || cache.getClass() != java.util.concurrent.ConcurrentHashMap.class
                && cache.getClass() != load("com.fasterxml.jackson.databind.util.LRUMap", cache.getClass().getClassLoader())
                && cache.getClass() != load("tools.jackson.databind.util.SimpleLookupCache", cache.getClass().getClassLoader())) {
                safe = false;
                return;
            }
            final BiConsumer<Object, Object> entry = (key, codec) -> {
                try {
                    cachedType(key, 0);
                    if (rootNameType == null) { codec(codec); }
                    else { rootName(codec, rootNameType); }
                } catch (final ReflectiveOperationException failure) {
                    throw new IllegalStateException("Cannot inspect Jackson cache entry", failure);
                }
            };
            if (cache instanceof Map<?, ?> map) {
                map.forEach(entry);
            } else {
                final Method contents = cache.getClass().getMethod("contents", BiConsumer.class);
                contents.invoke(cache, entry);
            }
        }

        void codec(final Object initial) throws ReflectiveOperationException {
            codec(initial, false);
        }

        void codec(final Object initial, final boolean registration) throws ReflectiveOperationException {
            final var pending = new ArrayDeque<Object>();
            final Set<Object> typeStateVisited = Collections.newSetFromMap(new IdentityHashMap<>());
            if (initial != null) { pending.add(initial); }
            while (!pending.isEmpty()) {
                final Object current = pending.removeFirst();
                if (!codecs.add(current)) { continue; }
                if (codecs.size() > 10000) {
                    throw new IllegalStateException("Jackson codec graph bound exceeded");
                }
                if (current instanceof Object[] array) {
                    for (final Object element : array) {
                        if (element != null) { pending.add(element); }
                    }
                    continue;
                }
                final Class<?> type = current.getClass();
                if (named(type, "com.fasterxml.jackson.databind.deser.impl.UnwrappedPropertyHandler")
                    || named(type, "tools.jackson.databind.deser.impl.UnwrappedPropertyHandler")) {
                    if (!standardJacksonType(type, ".deser.impl.UnwrappedPropertyHandler")) {
                        safe = false;
                        continue;
                    }
                    // These handlers retain resolved property codecs only in their two lists.
                    // Both supported Jackson versions create exact ArrayLists. Never invoke unknown lists.
                    for (final String name : List.of("_properties", "_creatorProperties")) {
                        final Object properties = read(current, name);
                        if (properties == null || properties.getClass() != java.util.ArrayList.class) {
                            safe = false;
                            continue;
                        }
                        for (final Object property : (List<?>) properties) {
                            if (property != null) {
                                if (!named(property.getClass(), "com.fasterxml.jackson.databind.deser.SettableBeanProperty")
                                    && !named(property.getClass(), "tools.jackson.databind.deser.SettableBeanProperty")) {
                                    safe = false;
                                } else { pending.add(property); }
                            }
                        }
                    }
                    continue;
                }
                if (!codecImplementation(type)) {
                    if (codecState(type)) { safe = false; }
                    continue;
                }
                // Exact codec identity does not prove the opaque callbacks' retained dependencies.
                if (standardJacksonType(type, ".deser.std.FunctionalScalarDeserializer")
                    && (read(current, "_stringFunction") != null || read(current, "_biFunction") != null)) {
                    safe = false;
                }
                // MapProperty and ChainedMapProperty are mutable per-call holders carrying arbitrary live
                // `_key`, `_value`, `_bean`, and `_beanFilter` objects; fail closed if retained.
                if (standardJacksonType(type, ".ser.std.MapProperty")
                    || standardJacksonType(type, ".ser.jdk.MapProperty")
                    || standardJacksonType(type, ".ser.jdk.MapSerializer$ChainedMapProperty")) {
                    safe = false;
                    continue;
                }
                // ThrowableDeserializer$StdPropNames stores ViewMatcher instances referencing view classes.
                if (standardJacksonType(type, ".deser.jdk.ThrowableDeserializer$StdPropNames")) {
                    inspectViewMatcher(read(current, "messageViews"), type.getClassLoader());
                    inspectViewMatcher(read(current, "suppressedViews"), type.getClassLoader());
                }
                // JsonValueProperty extends BeanProperty$Std (outside CODEC_TYPES_3) and holds `_enclosing`.
                if (standardJacksonType(type, ".ser.jackson.JsonValueSerializer$JsonValueProperty")) {
                    inspectBeanProperty(current, pending, typeStateVisited, 0);
                    continue;
                }
                if (named(type, "com.fasterxml.jackson.databind.ser.impl.ObjectIdWriter")
                    || named(type, "tools.jackson.databind.ser.impl.ObjectIdWriter")) {
                    // Identity generators can introduce an ID type absent from every bean signature.
                    // A missing or open ID binding cannot establish the retained codec's dependencies.
                    cachedBinding(read(current, "idType"), 0);
                    objectIdCollaborator(read(current, "generator"));
                } else if (named(type, "com.fasterxml.jackson.databind.deser.impl.ObjectIdReader")
                    || named(type, "tools.jackson.databind.deser.impl.ObjectIdReader")) {
                    cachedBinding(read(current, "_idType"), 0);
                    objectIdCollaborator(read(current, "generator"));
                    objectIdCollaborator(read(current, "resolver"));
                }
                final boolean serialization = named(type, "com.fasterxml.jackson.databind.ser.std.StdDelegatingSerializer")
                    || named(type, "tools.jackson.databind.ser.std.StdDelegatingSerializer")
                    || named(type, "tools.jackson.databind.ser.std.StdConvertingSerializer");
                if (serialization || named(type, "com.fasterxml.jackson.databind.deser.std.StdDelegatingDeserializer")
                    || named(type, "tools.jackson.databind.deser.std.StdDelegatingDeserializer")
                    || named(type, "tools.jackson.databind.deser.std.StdConvertingDeserializer")) {
                    // Module registrations need not appear in the cached key's annotations or signatures.
                    // Read the resolved delegate type and converter declaration, never execute converter code.
                    final Object delegateType = read(current, "_delegateType");
                    if (delegateType != null || !registration) { cachedBinding(delegateType, 0); }
                    final Object converter = read(current, "_converter");
                    objectIdCollaborator(converter);
                    final var dependencies = new ArrayDeque<Type>();
                    if (converter == null || !converterType(converter.getClass(), serialization, Map.of(),
                        Collections.newSetFromMap(new IdentityHashMap<>()), dependencies)) {
                        safe = false;
                    }
                    for (final Type dependency : dependencies) { properties(dependency); }
                }
                // A bean/container codec may retain delegating property codecs after their own keys
                // are evicted. Include their represented types, not just their implementation classes.
                // Follow Jackson-owned codec state, not application objects or accessors.
                for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
                    if (standardJacksonType(owner, ".introspect.ConcreteBeanPropertyBase")) {
                        inspectStandardPropertyMetadata(read(owner, current, "_metadata"), typeStateVisited);
                        final Object aliases = read(owner, current, "_aliases");
                        if (aliases != null) {
                            if (aliases.getClass() == java.util.ArrayList.class
                                || aliases.getClass() == Collections.emptyList().getClass()
                                || aliases.getClass() == Collections.singletonList(null).getClass()
                                || aliases.getClass() == List.of().getClass()
                                || aliases.getClass() == List.of(Object.class).getClass()) {
                                for (final Object alias : (List<?>) aliases) {
                                    inspectStandardPropertyName(alias);
                                }
                            } else {
                                safe = false;
                            }
                        }
                        continue;
                    }
                    if (!codecImplementation(owner)) { continue; }
                    for (final Field member : owner.getDeclaredFields()) {
                        if (!Modifier.isStatic(member.getModifiers()) && !member.getType().isPrimitive()) {
                            final Object nested = value(member, current);
                            if (nested != null
                                && (named(member.getType(), "com.fasterxml.jackson.databind.introspect.AnnotatedWithParams")
                                    || named(member.getType(), "tools.jackson.databind.introspect.AnnotatedWithParams"))
                                && !standardJacksonType(nested.getClass(), ".introspect.AnnotatedConstructor")
                                && !standardJacksonType(nested.getClass(), ".introspect.AnnotatedMethod")) { safe = false; }
                            if (member.getName().equals("_accessor")
                                && (standardJacksonType(owner, ".ser.std.JsonValueSerializer")
                                    || standardJacksonType(owner, ".ser.jackson.JsonValueSerializer"))) {
                                // Virtual/custom accessors or opaque _typeContext may own independent writers.
                                // Never invoke getValue().
                                if (nested == null
                                    || !standardJacksonType(nested.getClass(), ".introspect.AnnotatedField")
                                        && !standardJacksonType(nested.getClass(), ".introspect.AnnotatedMethod")) {
                                    safe = false;
                                } else {
                                    inspectStandardAnnotatedMember(nested, typeStateVisited);
                                }
                            } else if (nested != null
                                && (named(member.getType(), "com.fasterxml.jackson.databind.BeanProperty")
                                    || named(member.getType(), "tools.jackson.databind.BeanProperty"))) {
                                inspectBeanProperty(nested, pending, typeStateVisited, 0);
                            } else if (nested != null
                                && (named(member.getType(), "com.fasterxml.jackson.databind.util.ViewMatcher")
                                    || named(member.getType(), "tools.jackson.databind.util.ViewMatcher"))) {
                                inspectViewMatcher(nested, type.getClassLoader());
                            } else if (nested != null
                                && (named(member.getType(), "com.fasterxml.jackson.databind.PropertyName")
                                    || named(member.getType(), "tools.jackson.databind.PropertyName"))) {
                                inspectStandardPropertyName(nested);
                            } else if (nested != null
                                && (named(member.getType(), "com.fasterxml.jackson.databind.util.Annotations")
                                    || named(member.getType(), "tools.jackson.databind.util.Annotations"))) {
                                inspectAnnotations(nested);
                            } else if (nested != null
                                && (named(member.getType(), "com.fasterxml.jackson.databind.introspect.AnnotatedMember")
                                    || named(member.getType(), "tools.jackson.databind.introspect.AnnotatedMember")
                                    || named(member.getType(), "com.fasterxml.jackson.databind.introspect.AnnotatedField")
                                    || named(member.getType(), "tools.jackson.databind.introspect.AnnotatedField")
                                    || named(member.getType(), "com.fasterxml.jackson.databind.introspect.AnnotatedMethod")
                                    || named(member.getType(), "tools.jackson.databind.introspect.AnnotatedMethod")
                                    || named(member.getType(), "com.fasterxml.jackson.databind.introspect.AnnotatedParameter")
                                    || named(member.getType(), "tools.jackson.databind.introspect.AnnotatedParameter"))) {
                                inspectStandardAnnotatedMember(nested, typeStateVisited);
                            }
                            if (member.getName().equals("_internalSettings")
                                && (owner.getName().equals("com.fasterxml.jackson.databind.ser.BeanPropertyWriter")
                                    || owner.getName().equals("tools.jackson.databind.ser.BeanPropertyWriter"))) {
                                // Arbitrary internal settings can hold prefetched writers or codecs.
                                if (nested != null
                                    && !(nested.getClass() == java.util.HashMap.class && ((Map<?, ?>) nested).isEmpty())) {
                                    safe = false;
                                }
                            }
                            if (member.getName().equals("_nameTransformer")) { nameTransformer(nested); }
                            if (member.getName().equals("_suppressableValue")
                                && (owner.getName().equals("com.fasterxml.jackson.databind.ser.BeanPropertyWriter")
                                    || owner.getName().equals("tools.jackson.databind.ser.BeanPropertyWriter"))) {
                                // CUSTOM inclusion stores an application filter here. Never call equals().
                                suppression(nested, owner);
                            }
                            if (nested instanceof Class<?>) {
                                cachedType(nested, 0);
                            } else if (nested != null
                                && (named(nested.getClass(), "com.fasterxml.jackson.databind.JavaType")
                                    || named(nested.getClass(), "tools.jackson.databind.JavaType"))) {
                                cachedType(nested, 0);
                                codecFreeTypeState(nested, typeStateVisited);
                            } else if (nested != null && (nested instanceof Object[] || codecState(nested.getClass()))) {
                                pending.add(nested);
                            }
                        }
                    }
                }
            }
        }

        void inspectViewMatcher(final Object matcher, final ClassLoader loader) throws ReflectiveOperationException {
            if (matcher == null) {
                return;
            }
            final Class<?> type = matcher.getClass();
            if (standardJacksonType(type, ".util.ViewMatcher")) {
                return;
            }
            if (standardJacksonType(type, ".util.ViewMatcher$Single")) {
                final Object view = read(type, matcher, "_view");
                if (view instanceof Class<?> viewClass) {
                    cachedClass(viewClass);
                } else if (view != null) {
                    safe = false;
                }
                return;
            }
            if (standardJacksonType(type, ".util.ViewMatcher$Multi")) {
                final Object viewsObj = read(type, matcher, "_views");
                if (viewsObj == null) {
                    return;
                }
                if (viewsObj instanceof Class<?>[] views) {
                    for (final Class<?> view : views) {
                        if (view != null) {
                            cachedClass(view);
                        }
                    }
                    return;
                }
                safe = false;
                return;
            }
            safe = false;
        }

        void inspectBeanProperty(final Object property, final ArrayDeque<Object> pending,
            final Set<Object> typeStateVisited, final int depth) throws ReflectiveOperationException {
            if (property == null) {
                return;
            }
            if (depth > 32) {
                safe = false;
                return;
            }
            final Class<?> type = property.getClass();
            final boolean isJsonValueProperty = standardJacksonType(type, ".ser.jackson.JsonValueSerializer$JsonValueProperty");
            final boolean isStdProperty = standardJacksonType(type, ".BeanProperty$Std");
            if (isJsonValueProperty || isStdProperty) {
                final Class<?> stdClass = isStdProperty ? type : type.getSuperclass();
                if (!standardJacksonType(stdClass, ".BeanProperty$Std")) {
                    safe = false;
                    return;
                }
                final Object propType = read(stdClass, property, "_type");
                cachedType(propType, 0);
                if (propType != null) {
                    codecFreeTypeState(propType, typeStateVisited);
                }
                inspectStandardPropertyName(read(stdClass, property, "_name"));
                inspectStandardPropertyName(read(stdClass, property, "_wrapperName"));
                inspectStandardAnnotatedMember(read(stdClass, property, "_member"), typeStateVisited);
                inspectStandardPropertyMetadata(read(stdClass, property, "_metadata"), typeStateVisited);
                if (isJsonValueProperty) {
                    final Object enclosing = read(type, property, "_enclosing");
                    if (enclosing != null) {
                        inspectBeanProperty(enclosing, pending, typeStateVisited, depth + 1);
                    }
                }
                return;
            }
            if (standardJacksonType(type, ".BeanProperty$Bogus")) {
                return;
            }
            if (codecState(type)) {
                pending.add(property);
                return;
            }
            // Any custom/opaque BeanProperty implementation could retain custom writers or codecs.
            safe = false;
        }

        void inspectStandardAnnotatedMember(final Object member, final Set<Object> typeStateVisited)
            throws ReflectiveOperationException {
            if (member == null) {
                return;
            }
            final Class<?> memberType = member.getClass();
            if (standardJacksonType(memberType, ".introspect.AnnotatedField")) {
                final Object fieldObj = read(memberType, member, "_field");
                if (fieldObj instanceof Field f) {
                    cachedClass(f.getDeclaringClass());
                } else if (fieldObj != null) {
                    safe = false;
                }
                inspectAnnotatedMemberState(member, typeStateVisited);
                return;
            }
            if (standardJacksonType(memberType, ".introspect.AnnotatedMethod")) {
                final Object methodObj = read(memberType, member, "_method");
                if (methodObj instanceof java.lang.reflect.Method m) {
                    cachedClass(m.getDeclaringClass());
                } else if (methodObj != null) {
                    safe = false;
                }
                inspectAnnotatedMemberState(member, typeStateVisited);
                return;
            }
            if (standardJacksonType(memberType, ".introspect.AnnotatedConstructor")) {
                final Object ctorObj = read(memberType, member, "_constructor");
                if (ctorObj instanceof java.lang.reflect.Constructor<?> c) {
                    cachedClass(c.getDeclaringClass());
                } else if (ctorObj != null) {
                    safe = false;
                }
                inspectAnnotatedMemberState(member, typeStateVisited);
                return;
            }
            if (standardJacksonType(memberType, ".introspect.AnnotatedParameter")) {
                final Object paramType = read(memberType, member, "_type");
                if (paramType != null) {
                    cachedType(paramType, 0);
                    codecFreeTypeState(paramType, typeStateVisited);
                }
                final Object owner = read(memberType, member, "_owner");
                if (owner != null) {
                    if (!standardJacksonType(owner.getClass(), ".introspect.AnnotatedConstructor")
                        && !standardJacksonType(owner.getClass(), ".introspect.AnnotatedMethod")) {
                        safe = false;
                    } else {
                        inspectStandardAnnotatedMember(owner, typeStateVisited);
                    }
                }
                inspectAnnotatedMemberState(member, typeStateVisited);
                return;
            }
            safe = false;
        }

        void inspectAnnotatedMemberState(final Object member, final Set<Object> typeStateVisited)
            throws ReflectiveOperationException {
            final Object typeContext = read(member, "_typeContext");
            if (typeContext != null) {
                final Class<?> ctxType = typeContext.getClass();
                if (standardJacksonType(ctxType, ".introspect.TypeResolutionContext$Empty")) {
                    inspectTypeResolutionFactory(read(ctxType, typeContext, "_typeFactory"));
                } else if (standardJacksonType(ctxType, ".introspect.TypeResolutionContext$Basic")) {
                    inspectTypeResolutionFactory(read(ctxType, typeContext, "_typeFactory"));
                    final Object bindings = read(ctxType, typeContext, "_bindings");
                    if (bindings != null) {
                        codecFreeTypeState(bindings, typeStateVisited);
                    }
                } else if (standardJacksonType(ctxType, ".introspect.AnnotatedClass")) {
                    inspectAnnotatedClass(typeContext, typeStateVisited);
                } else {
                    safe = false;
                }
            }
            inspectAnnotations(read(member, "_annotations"));
            if (standardJacksonType(member.getClass(), ".introspect.AnnotatedMethod")
                || standardJacksonType(member.getClass(), ".introspect.AnnotatedConstructor")) {
                final Object paramAnnotations = read(member, "_paramAnnotations");
                if (paramAnnotations instanceof Object[] array) {
                    for (final Object element : array) {
                        inspectAnnotations(element);
                    }
                } else if (paramAnnotations != null) {
                    safe = false;
                }
            }
        }

        void inspectAnnotations(final Object annotations) throws ReflectiveOperationException {
            if (annotations == null) {
                return;
            }
            final Class<?> type = annotations.getClass();
            if (standardJacksonType(type, ".introspect.AnnotationCollector$NoAnnotations")) {
                return;
            }
            if (standardJacksonType(type, ".introspect.AnnotationCollector$OneAnnotation")) {
                inspectAnnotationEntry(read(type, annotations, "_type"), read(type, annotations, "_value"));
                return;
            }
            if (standardJacksonType(type, ".introspect.AnnotationCollector$TwoAnnotations")) {
                inspectAnnotationEntry(read(type, annotations, "_type1"), read(type, annotations, "_value1"));
                inspectAnnotationEntry(read(type, annotations, "_type2"), read(type, annotations, "_value2"));
                return;
            }
            if (standardJacksonType(type, ".introspect.AnnotationMap")) {
                final Object map = read(type, annotations, "_annotations");
                if (map == null) {
                    return;
                }
                if (map.getClass() != java.util.HashMap.class
                    && map.getClass() != Collections.singletonMap(Object.class, null).getClass()) {
                    safe = false;
                    return;
                }
                for (final var entry : ((Map<?, ?>) map).entrySet()) {
                    inspectAnnotationEntry(entry.getKey(), entry.getValue());
                }
                return;
            }
            safe = false;
        }

        void inspectAnnotationEntry(final Object key, final Object value) {
            if (!(key instanceof Class<?> annotationType)
                || !java.lang.annotation.Annotation.class.isAssignableFrom(annotationType)
                || !isJdkAnnotationProxy(value)) {
                safe = false;
                return;
            }
            cachedClass(annotationType);
        }

        private static boolean isJdkAnnotationProxy(final Object value) {
            return value != null
                && java.lang.reflect.Proxy.isProxyClass(value.getClass())
                && "sun.reflect.annotation.AnnotationInvocationHandler".equals(
                    java.lang.reflect.Proxy.getInvocationHandler(value).getClass().getName());
        }

        void inspectAnnotatedClass(final Object annotatedClass, final Set<Object> typeStateVisited)
            throws ReflectiveOperationException {
            final Class<?> acClass = annotatedClass.getClass();
            final boolean jackson2 = acClass.getName().startsWith("com.fasterxml.jackson.");
            final String prefix = jackson2 ? "com.fasterxml.jackson" : "tools.jackson";
            final Object acType = read(acClass, annotatedClass, "_type");
            if (acType != null) {
                cachedType(acType, 0);
                codecFreeTypeState(acType, typeStateVisited);
            }
            final Object rawClass = read(acClass, annotatedClass, "_class");
            if (rawClass instanceof Class<?> c) {
                cachedClass(c);
            } else if (rawClass != null) {
                safe = false;
            }
            final Object primaryMixIn = read(acClass, annotatedClass, "_primaryMixIn");
            if (primaryMixIn instanceof Class<?> c) {
                cachedClass(c);
            } else if (primaryMixIn != null) {
                safe = false;
            }
            final Object bindings = read(acClass, annotatedClass, "_bindings");
            if (bindings != null) {
                codecFreeTypeState(bindings, typeStateVisited);
            }
            final Object superTypes = read(acClass, annotatedClass, "_superTypes");
            if (superTypes != null) {
                if (superTypes.getClass() == java.util.ArrayList.class
                    || superTypes.getClass() == Collections.emptyList().getClass()
                    || superTypes.getClass() == Collections.singletonList(null).getClass()
                    || superTypes.getClass() == List.of().getClass()
                    || superTypes.getClass() == List.of(Object.class).getClass()) {
                    for (final Object st : (List<?>) superTypes) {
                        if (st != null) {
                            cachedType(st, 0);
                            codecFreeTypeState(st, typeStateVisited);
                        }
                    }
                } else {
                    safe = false;
                }
            }
            inspectAnnotations(read(acClass, annotatedClass, "_classAnnotations"));
            if (jackson2) {
                inspectTypeResolutionFactory(read(acClass, annotatedClass, "_typeFactory"));
                final Object introspector = read(acClass, annotatedClass, "_annotationIntrospector");
                if (introspector != null) {
                    annotationIntrospector(introspector, prefix);
                }
            } else {
                final Object config = read(acClass, annotatedClass, "_config");
                if (config != null) {
                    inspectMapperConfiguration(config, prefix, false, acClass.getClassLoader());
                }
            }
            final Object mixInResolver = read(acClass, annotatedClass, "_mixInResolver");
            if (mixInResolver != null) {
                if (standardJacksonType(mixInResolver.getClass(), ".SerializationConfig")
                    || standardJacksonType(mixInResolver.getClass(), ".DeserializationConfig")) {
                    inspectMapperConfiguration(mixInResolver, prefix, jackson2, acClass.getClassLoader());
                } else {
                    mixIns(mixInResolver, prefix);
                }
            }
        }

        void inspectTypeResolutionFactory(final Object factory) throws ReflectiveOperationException {
            if (factory == null) {
                return;
            }
            final String name = factory.getClass().getName();
            if ("com.fasterxml.jackson.databind.type.TypeFactory".equals(name)) {
                typeFactory(factory, "com.fasterxml.jackson");
            } else if ("tools.jackson.databind.type.TypeFactory".equals(name)) {
                typeFactory(factory, "tools.jackson");
            } else {
                safe = false;
            }
        }

        void inspectStandardPropertyName(final Object name) throws ReflectiveOperationException {
            if (name == null) {
                return;
            }
            final Class<?> type = name.getClass();
            if (!standardJacksonType(type, ".PropertyName")) {
                safe = false;
                return;
            }
            final Object encoded = read(type, name, "_encodedSimple");
            if (encoded != null && !standardCoreType(encoded.getClass(), ".io.SerializedString")) {
                safe = false;
            }
        }

        void inspectStandardPropertyMetadata(final Object metadata, final Set<Object> typeStateVisited)
            throws ReflectiveOperationException {
            if (metadata == null) {
                return;
            }
            final Class<?> type = metadata.getClass();
            if (!standardJacksonType(type, ".PropertyMetadata")) {
                safe = false;
                return;
            }
            final Object mergeInfo = read(type, metadata, "_mergeInfo");
            if (mergeInfo != null) {
                if (!standardJacksonType(mergeInfo.getClass(), ".PropertyMetadata$MergeInfo")) {
                    safe = false;
                    return;
                }
                inspectStandardAnnotatedMember(read(mergeInfo.getClass(), mergeInfo, "getter"), typeStateVisited);
            }
        }

        boolean standardCoreType(final Class<?> type, final String suffix) {
            for (final String prefix : List.of("com.fasterxml.jackson.core", "tools.jackson.core")) {
                final String expected = prefix + suffix;
                if (type.getName().equals(expected)) {
                    final Class<?> coreAnchor = load(prefix + ".JsonFactory", type.getClassLoader());
                    if (coreAnchor == null) {
                        final Class<?> tokenAnchor = load(prefix + ".TokenStreamFactory", type.getClassLoader());
                        return tokenAnchor != null && type == load(expected, tokenAnchor.getClassLoader());
                    }
                    return type == load(expected, coreAnchor.getClassLoader());
                }
            }
            return false;
        }

        void nameTransformer(final Object initial) throws ReflectiveOperationException {
            final var pending = new ArrayDeque<Object>();
            pending.add(Objects.requireNonNull(initial, "unwrapping name transformer"));
            int inspected = 0;
            while (!pending.isEmpty()) {
                if (++inspected > 2000) { throw new IllegalStateException("Jackson name transformer bound exceeded"); }
                final Object current = pending.removeFirst();
                final Class<?> type = current.getClass();
                if (standardJacksonType(type, ".util.NameTransformer$Chained")) {
                    pending.add(Objects.requireNonNull(read(current, "_t1"), "first transformer"));
                    pending.add(Objects.requireNonNull(read(current, "_t2"), "second transformer"));
                } else if (!standardJacksonType(type, ".util.NameTransformer$NopTransformer")
                    && !standardJacksonType(type, ".util.NameTransformer$1")
                    && !standardJacksonType(type, ".util.NameTransformer$2")
                    && !standardJacksonType(type, ".util.NameTransformer$3")) {
                    safe = false;
                }
            }
        }

        void suppression(final Object filter, final Class<?> owner) throws ReflectiveOperationException {
            if (filter == null || filter == read(owner, null, "MARKER_FOR_EMPTY")) { return; }
            final Class<?> type = filter.getClass();
            // Exact intrinsic scalar defaults have no opaque retained state. Number subclasses do not.
            if (type != String.class && type != Boolean.class && type != Byte.class && type != Short.class
                && type != Integer.class && type != Long.class && type != Float.class && type != Double.class
                && type != Character.class) { safe = false; }
        }

        void propertyFilter(final Object filter) throws ReflectiveOperationException {
            final Class<?> type = filter.getClass();
            final String standard = named(type, "com.fasterxml.jackson.databind.ser.PropertyFilter")
                ? "com.fasterxml.jackson.databind.ser.impl.SimpleBeanPropertyFilter"
                : "tools.jackson.databind.ser.std.SimpleBeanPropertyFilter";
            if (type == load(standard, type.getClassLoader())) { return; }
            final Object properties;
            if (type == load(standard + "$FilterExceptFilter", type.getClassLoader())) {
                properties = read(filter, "_propertiesToInclude");
            } else if (type == load(standard + "$SerializeExceptFilter", type.getClassLoader())) {
                properties = read(filter, "_propertiesToExclude");
            } else {
                // Direct interface implementations and subclasses can retain independent writers.
                safe = false;
                return;
            }
            // Stock filters retain only property-name sets. Reject opaque containers before traversal.
            if (properties == null || properties.getClass() != java.util.HashSet.class
                && properties.getClass() != java.util.LinkedHashSet.class
                && properties.getClass() != Collections.emptySet().getClass()
                && properties.getClass() != Collections.singleton("").getClass()
                && properties.getClass() != Set.of().getClass()
                && properties.getClass() != Set.of("").getClass()) {
                safe = false;
                return;
            }
            final Set<?> names = (Set<?>) properties;
            if (names.size() > 10000) { safe = false; return; }
            for (final Object name : names) {
                if (!(name instanceof String)) { safe = false; }
            }
        }

        boolean codecState(final Class<?> type) {
            if (named(type, "com.fasterxml.jackson.databind.JsonSerializer")
                || named(type, "com.fasterxml.jackson.databind.ser.PropertyFilter")
                || named(type, "tools.jackson.databind.ser.PropertyFilter")
                || named(type, "com.fasterxml.jackson.databind.JsonDeserializer")
                || named(type, "com.fasterxml.jackson.databind.KeyDeserializer")
                || named(type, "tools.jackson.databind.ValueSerializer")
                || named(type, "tools.jackson.databind.ValueDeserializer")
                || named(type, "tools.jackson.databind.KeyDeserializer")
                || named(type, "com.fasterxml.jackson.databind.deser.NullValueProvider")
                || named(type, "tools.jackson.databind.deser.NullValueProvider")
                || named(type, "com.fasterxml.jackson.databind.jsontype.TypeSerializer")
                || named(type, "tools.jackson.databind.jsontype.TypeSerializer")
                || named(type, "com.fasterxml.jackson.databind.jsontype.TypeDeserializer")
                || named(type, "tools.jackson.databind.jsontype.TypeDeserializer")) {
                return true;
            }
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                final String name = current.getName();
                if (name.startsWith("com.fasterxml.jackson.databind.ser.")
                    || name.startsWith("com.fasterxml.jackson.databind.deser.")
                    || name.startsWith("tools.jackson.databind.ser.")
                    || name.startsWith("tools.jackson.databind.deser.")) { return true; }
            }
            return false;
        }

        void objectIdCollaborator(final Object collaborator) throws ReflectiveOperationException {
            if (collaborator == null) { safe = false; return; }
            cachedClass(collaborator.getClass());
            // Read only this collaborator's fields. Opaque retained objects may hide prefetched codecs;
            // do not execute generator/resolver methods or walk arbitrary application object graphs.
            for (Class<?> owner = collaborator.getClass(); owner != null; owner = owner.getSuperclass()) {
                for (final Field member : owner.getDeclaredFields()) {
                    if (!Modifier.isStatic(member.getModifiers()) && !member.getType().isPrimitive()) {
                        final Object retained = value(member, collaborator);
                        if (retained instanceof Class<?> type) { cachedClass(type); }
                        else if (retained != null) { safe = false; }
                    }
                }
            }
        }

        boolean codecImplementation(final Class<?> type) {
            final String name = type.getName();
            for (final String mapperName : List.of(JACKSON_2, JACKSON_3)) {
                final String prefix = mapperName.substring(0, mapperName.lastIndexOf('.') + 1);
                final Set<String> implementations = mapperName.equals(JACKSON_2) ? CODEC_TYPES_2 : CODEC_TYPES_3;
                if (name.startsWith(prefix) && implementations.contains(name.substring(prefix.length()))) {
                    final Class<?> mapperType = load(mapperName, type.getClassLoader());
                    return mapperType != null && type == load(name, mapperType.getClassLoader());
                }
            }
            return false;
        }

        void cachedType(final Object key, final int depth) throws ReflectiveOperationException {
            if (key == null) {
                return;
            }
            if (depth > 8) {
                throw new IllegalStateException("Jackson type bound exceeded");
            }
            if (key instanceof Class<?> type) {
                if (Map.class.isAssignableFrom(type) || Iterable.class.isAssignableFrom(type)) {
                    // A raw container key cannot prove its runtime content types, even after eviction.
                    safe = false;
                } else if (type.isArray()) {
                    property(type.getComponentType(), new ArrayDeque<>());
                }
                properties(type);
            } else if (standardJacksonType(key.getClass(), ".type.ClassKey")) {
                cachedType(read(key, "_class"), depth + 1);
            } else if (standardJacksonType(key.getClass(), ".util.TypeKey")) {
                cachedType(read(key, "_class"), depth + 1);
                cachedType(read(key, "_type"), depth + 1);
            } else {
                // Establish exact layouts before reading JavaType state, including nested bindings.
                // Application subclasses must never receive even a seemingly harmless virtual query.
                if (!standardJavaType(key)) { safe = false; return; }
                properties((Class<?>) read(key, "_class"));
                final Object bindings = read(key, "_bindings");
                if (bindings == null || !standardJacksonType(bindings.getClass(), ".type.TypeBindings")) {
                    safe = false;
                    return;
                }
                final Object[] types = (Object[]) read(bindings, "_types");
                if (types.length > 10000) { throw new IllegalStateException("Jackson type binding bound exceeded"); }
                for (final Object binding : types) { cachedBinding(binding, depth + 1); }
                // Array and erased container content need not appear in the generic bindings.
                switch (key.getClass().getSimpleName()) {
                    case "ArrayType" -> cachedBinding(read(key, "_componentType"), depth + 1);
                    case "CollectionType", "CollectionLikeType" -> cachedBinding(read(key, "_elementType"), depth + 1);
                    case "MapType", "MapLikeType" -> {
                        cachedBinding(read(key, "_keyType"), depth + 1);
                        cachedBinding(read(key, "_valueType"), depth + 1);
                    }
                    case "ReferenceType" -> cachedBinding(read(key, "_referencedType"), depth + 1);
                    case "IterationType" -> cachedBinding(read(key, "_iteratedType"), depth + 1);
                    default -> { }
                }
            }
        }

        boolean standardJacksonType(final Class<?> type, final String suffix) {
            return type == load("com.fasterxml.jackson.databind" + suffix, type.getClassLoader())
                || type == load("tools.jackson.databind" + suffix, type.getClassLoader());
        }

        boolean standardJavaType(final Object type) {
            for (final String kind : List.of("SimpleType", "ArrayType", "CollectionType", "CollectionLikeType",
                "MapType", "MapLikeType", "ReferenceType", "IterationType")) {
                if (standardJacksonType(type.getClass(), ".type." + kind)) { return true; }
            }
            return false;
        }

        void cachedBinding(final Object binding, final int depth) throws ReflectiveOperationException {
            if (binding == null || !standardJavaType(binding)) {
                safe = false;
                return;
            }
            property((Class<?>) read(binding, "_class"), new ArrayDeque<>());
            cachedType(binding, depth);
        }

        void cachedClass(final Class<?> type) {
            if (type == null || !cachedClasses.add(type)) {
                return;
            }
            final String name = type.getName();
            if (changedNames.stream().anyMatch(changed -> name.equals(changed)
                || name.startsWith(changed + "$")) || changedClasses.stream().anyMatch(changed ->
                    changed.isAssignableFrom(type) || type.isAssignableFrom(changed) && type != Object.class)) {
                safe = false;
            }
            // Cached codecs include inherited properties and enclosing/nest metadata. Read loaded types only.
            cachedClass(type.getComponentType());
            cachedClass(type.getSuperclass());
            for (final Class<?> contract : type.getInterfaces()) {
                cachedClass(contract);
            }
            cachedClass(type.getEnclosingClass());
            cachedClass(type.getNestHost());
        }

        void properties(final Type initial) {
            final var pending = new ArrayDeque<Type>();
            pending.add(initial);
            while (!pending.isEmpty()) {
                final Type current = pending.removeFirst();
                if (!propertyTypes.add(current)) {
                    continue;
                }
                if (propertyTypes.size() > 2000) {
                    throw new IllegalStateException("Jackson property type graph bound exceeded");
                }
                if (current instanceof ParameterizedType parameterized) {
                    pending.add(parameterized.getRawType());
                    if (parameterized.getOwnerType() != null) {
                        pending.add(parameterized.getOwnerType());
                    }
                    Collections.addAll(pending, parameterized.getActualTypeArguments());
                } else if (current instanceof GenericArrayType array) {
                    pending.add(array.getGenericComponentType());
                } else if (current instanceof TypeVariable<?> variable) {
                    Collections.addAll(pending, variable.getBounds());
                } else if (current instanceof WildcardType wildcard) {
                    Collections.addAll(pending, wildcard.getUpperBounds());
                    Collections.addAll(pending, wildcard.getLowerBounds());
                } else if (current instanceof Class<?> type) {
                    cachedClass(type);
                    polymorphism(type, pending);
                    builders(type, pending);
                    if (type.isArray()) {
                        pending.add(type.getComponentType());
                    }
                    if (type.getGenericSuperclass() != null) {
                        pending.add(type.getGenericSuperclass());
                    }
                    Collections.addAll(pending, type.getGenericInterfaces());
                    // Only intrinsic scalar signatures are terminal. JDK/library beans can retain
                    // runtime property codecs too, e.g. PropertyChangeEvent.newValue is Object-valued.
                    // Inspect signatures only: no JDK field access or bean accessor execution.
                    if (type.isPrimitive() || type == Object.class || type == String.class
                        || type == Boolean.class || type == Byte.class || type == Short.class
                        || type == Integer.class || type == Long.class || type == Float.class
                        || type == Double.class || type == Character.class || type == Void.class) {
                        continue;
                    }
                    for (final Field field : type.getDeclaredFields()) {
                        if (!Modifier.isStatic(field.getModifiers())) {
                            polymorphism(field, pending);
                            property(field.getGenericType(), pending);
                        }
                    }
                    for (final Method method : type.getDeclaredMethods()) {
                        if (jacksonSignature(method, pending)) {
                            polymorphism(method, pending);
                            property(method.getGenericReturnType(), pending);
                            for (final Type parameter : method.getGenericParameterTypes()) {
                                property(parameter, pending);
                            }
                            continue;
                        }
                        if (Modifier.isStatic(method.getModifiers())) {
                            continue;
                        }
                        polymorphism(method, pending);
                        final String name = method.getName();
                        if (method.getParameterCount() == 0 && method.getReturnType() != void.class
                            && (name.startsWith("get") || name.startsWith("is"))) {
                            property(method.getGenericReturnType(), pending);
                        } else if (method.getParameterCount() == 1 && name.startsWith("set")) {
                            property(method.getGenericParameterTypes()[0], pending);
                        }
                    }
                    for (final var constructor : type.getDeclaredConstructors()) {
                        // Mapper configuration can select an unannotated constructor as an implicit creator.
                        jacksonSignature(constructor, pending);
                        polymorphism(constructor, pending);
                        for (final Type parameter : constructor.getGenericParameterTypes()) {
                            property(parameter, pending);
                        }
                    }
                    if (type.isRecord()) {
                        for (final var component : type.getRecordComponents()) {
                            polymorphism(component, pending);
                            property(component.getGenericType(), pending);
                        }
                    }
                } else {
                    throw new IllegalStateException("Unknown Jackson property type: " + current);
                }
            }
        }

        void builders(final Class<?> type, final ArrayDeque<Type> pending) {
            for (final var annotation : effectiveAnnotationValues(type).values()) {
                final String name = annotation.annotationType().getName();
                if (name.equals("com.fasterxml.jackson.databind.annotation.JsonDeserialize")
                    || name.equals("tools.jackson.databind.annotation.JsonDeserialize")) {
                    try {
                        final Object builder = annotation.annotationType().getMethod("builder").invoke(annotation);
                        if (!(builder instanceof Class<?> builderClass)) {
                            throw new IllegalStateException("Cannot establish Jackson builder class");
                        }
                        if (builderClass != Void.class) {
                            builderProperties(builderClass, pending);
                        }
                    } catch (final ReflectiveOperationException failure) {
                        throw new IllegalStateException("Cannot resolve Jackson builder class", failure);
                    }
                } else if (name.equals("com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder")
                    || name.equals("tools.jackson.databind.annotation.JsonPOJOBuilder")) {
                    builderProperties(type, pending);
                }
            }
        }

        void builderProperties(final Class<?> builder, final ArrayDeque<Type> pending) {
            pending.add(builder);
            // Builder codecs live under the value key. Include fluent/custom-prefix signatures,
            // even without JsonPOJOBuilder, without invoking Jackson introspection or builder code.
            final var methods = new java.util.HashSet<Method>(List.of(builder.getMethods()));
            for (Class<?> current = builder; current != null && current != Object.class; current = current.getSuperclass()) {
                pending.add(current);
                Collections.addAll(methods, current.getDeclaredMethods());
            }
            for (final Method method : methods) {
                if (!Modifier.isStatic(method.getModifiers()) && method.getDeclaringClass() != Object.class) {
                    polymorphism(method, pending);
                    for (final Type parameter : method.getGenericParameterTypes()) {
                        property(parameter, pending);
                    }
                }
            }
        }

        void property(final Type initial, final ArrayDeque<Type> pending) {
            // Keep property positions separate from superclass edges: every bean extends Object,
            // but an Object-valued property can retain a codec for any runtime subtype.
            final var references = new ArrayDeque<Type>();
            references.add(initial);
            pending.add(initial);
            while (!references.isEmpty()) {
                final Type current = references.removeFirst();
                if (!declaredProperties.add(current)) {
                    continue;
                }
                if (declaredProperties.size() > 2000) {
                    throw new IllegalStateException("Jackson declared property type bound exceeded");
                }
                if (current instanceof Class<?> type) {
                    // Unrelated declarations can still overlap at a runtime subtype (Base + Contract).
                    // Only a final concrete value type can prove disjointness. Never enumerate subtypes.
                    if (!type.isPrimitive() && !type.isArray() && (!Modifier.isFinal(type.getModifiers())
                        || type.isInterface() || Modifier.isAbstract(type.getModifiers())
                        || changedClasses.size() != changedNames.size() || changedClasses.stream().anyMatch(changed ->
                            type.isAssignableFrom(changed) || changed.isAssignableFrom(type)))) {
                        safe = false;
                    }
                    if (type.isArray()) {
                        references.add(type.getComponentType());
                    }
                } else if (current instanceof ParameterizedType parameterized) {
                    references.add(parameterized.getRawType());
                    Collections.addAll(references, parameterized.getActualTypeArguments());
                } else if (current instanceof GenericArrayType array) {
                    references.add(array.getGenericComponentType());
                } else if (current instanceof TypeVariable<?> variable) {
                    safe = false;
                    Collections.addAll(references, variable.getBounds());
                } else if (current instanceof WildcardType wildcard) {
                    safe = false;
                    Collections.addAll(references, wildcard.getUpperBounds());
                    Collections.addAll(references, wildcard.getLowerBounds());
                } else {
                    throw new IllegalStateException("Unknown Jackson declared property type: " + current);
                }
            }
        }

        boolean jacksonSignature(final Executable member, final ArrayDeque<Type> pending) {
            boolean annotated = jacksonAnnotated(member);
            for (final var parameter : member.getParameters()) {
                polymorphism(parameter, pending);
                annotated |= jacksonAnnotated(parameter);
            }
            return annotated;
        }

        boolean jacksonAnnotated(final AnnotatedElement element) {
            for (final Class<?> annotation : effectiveAnnotations(element)) {
                final String name = annotation.getName();
                if (name.startsWith("com.fasterxml.jackson.") || name.startsWith("tools.jackson.")) {
                    return true;
                }
            }
            return false;
        }

        void polymorphism(final AnnotatedElement element, final ArrayDeque<Type> pending) {
            for (final var annotation : effectiveAnnotationValues(element).values()) {
                final String name = annotation.annotationType().getName();
                if (name.equals("com.fasterxml.jackson.annotation.JsonTypeInfo")
                    || name.equals("com.fasterxml.jackson.annotation.JsonSubTypes")
                    || name.equals("tools.jackson.annotation.JsonTypeInfo")
                    || name.equals("tools.jackson.annotation.JsonSubTypes")) {
                    safe = false;
                }
                final boolean serialization = name.equals("com.fasterxml.jackson.databind.annotation.JsonSerialize")
                    || name.equals("tools.jackson.databind.annotation.JsonSerialize");
                if (serialization || name.equals("com.fasterxml.jackson.databind.annotation.JsonDeserialize")
                    || name.equals("tools.jackson.databind.annotation.JsonDeserialize")) {
                    for (final String attribute : List.of("converter", "contentConverter")) {
                        try {
                            final Object converter = annotation.annotationType().getMethod(attribute).invoke(annotation);
                            if (!(converter instanceof Class<?> converterClass)) {
                                throw new IllegalStateException("Cannot establish Jackson converter class");
                            }
                            if (!converterClass.getName().equals(name.substring(0, name.indexOf(".annotation."))
                                + ".util.Converter$None")) {
                                pending.add(converterClass);
                                if (!converterType(converterClass, serialization, Map.of(),
                                    Collections.newSetFromMap(new IdentityHashMap<>()), pending)) {
                                    safe = false;
                                }
                            }
                        } catch (final ReflectiveOperationException failure) {
                            throw new IllegalStateException("Cannot resolve Jackson converter type", failure);
                        }
                    }
                }
            }
        }

        boolean converterType(final Type declaration, final boolean serialization, final Map<TypeVariable<?>, Type> inherited,
            final Set<Class<?>> visited, final ArrayDeque<Type> pending) {
            final Class<?> raw;
            final Map<TypeVariable<?>, Type> bindings = new java.util.HashMap<>(inherited);
            if (declaration instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> type) {
                raw = type;
                final TypeVariable<?>[] variables = raw.getTypeParameters();
                final Type[] arguments = parameterized.getActualTypeArguments();
                for (int index = 0; index < variables.length; index++) {
                    Type argument = arguments[index];
                    final Set<Type> resolved = Collections.newSetFromMap(new IdentityHashMap<>());
                    while (argument instanceof TypeVariable<?> variable && inherited.containsKey(variable)
                        && resolved.add(argument)) {
                        argument = inherited.get(variable);
                    }
                    bindings.put(variables[index], argument);
                }
            } else if (declaration instanceof Class<?> type) {
                raw = type;
            } else {
                return false;
            }
            if (!visited.add(raw) || visited.size() > 2000) {
                return false;
            }
            if (raw.getName().equals("com.fasterxml.jackson.databind.util.Converter")
                || raw.getName().equals("tools.jackson.databind.util.Converter")) {
                final Type converted = bindings.get(raw.getTypeParameters()[serialization ? 1 : 0]);
                if (converted == null) { return false; }
                property(converted, pending);
                return true;
            }
            // A user override can return a type unrelated to its generic signature. Never execute it.
            for (final Method method : raw.getDeclaredMethods()) {
                if (method.getName().equals(serialization ? "getOutputType" : "getInputType")
                    && !raw.getName().equals("com.fasterxml.jackson.databind.util.StdConverter")
                    && !raw.getName().equals("tools.jackson.databind.util.StdConverter")) {
                    safe = false;
                }
            }
            if (raw.getGenericSuperclass() != null
                && converterType(raw.getGenericSuperclass(), serialization, bindings, visited, pending)) {
                return true;
            }
            for (final Type contract : raw.getGenericInterfaces()) {
                if (converterType(contract, serialization, bindings, visited, pending)) { return true; }
            }
            return false;
        }

        Set<Class<?>> effectiveAnnotations(final AnnotatedElement element) {
            return effectiveAnnotationValues(element).keySet();
        }

        Map<Class<?>, java.lang.annotation.Annotation> effectiveAnnotationValues(final AnnotatedElement element) {
            final Map<Class<?>, java.lang.annotation.Annotation> annotations = new IdentityHashMap<>();
            final var pending = new ArrayDeque<java.lang.annotation.Annotation>();
            Collections.addAll(pending, element.getDeclaredAnnotations());
            while (!pending.isEmpty()) {
                final var annotation = pending.removeFirst();
                final Class<?> current = annotation.annotationType();
                if (annotations.putIfAbsent(current, annotation) != null) {
                    continue;
                }
                if (annotations.size() > 2000) {
                    throw new IllegalStateException("Jackson annotation bundle bound exceeded");
                }
                final var metaAnnotations = current.getDeclaredAnnotations();
                boolean bundle = false;
                for (final var meta : metaAnnotations) {
                    final String name = meta.annotationType().getName();
                    bundle |= name.equals("com.fasterxml.jackson.annotation.JacksonAnnotationsInside")
                        || name.equals("tools.jackson.annotation.JacksonAnnotationsInside");
                }
                if (bundle) {
                    for (final var meta : metaAnnotations) {
                        pending.add(meta);
                    }
                }
            }
            return annotations;
        }
    }

    private static Object passiveAdvisedConfiguration(final Object candidate) throws ReflectiveOperationException {
        final Class<?> type = candidate.getClass();
        final ClassLoader loader = type.getClassLoader();
        final Object handler;
        final Class<?> trusted;
        if (java.lang.reflect.Proxy.isProxyClass(type)) {
            handler = java.lang.reflect.Proxy.getInvocationHandler(candidate);
            trusted = load("org.springframework.aop.framework.JdkDynamicAopProxy", loader);
        } else if (named(type, "org.springframework.cglib.proxy.Factory")) {
            handler = value(type.getDeclaredField("CGLIB$CALLBACK_4"), candidate);
            trusted = load("org.springframework.aop.framework.CglibAopProxy$AdvisedDispatcher", loader);
        } else {
            throw new IllegalStateException("Unverified Advised implementation");
        }
        // Read only verified Spring dispatch metadata, never an Advised getter or CGLIB callback.
        if (handler == null || handler.getClass() != trusted) {
            throw new IllegalStateException("Unverified Advised dispatch");
        }
        final Object configuration = value(trusted.getDeclaredField("advised"), handler);
        if (configuration != null) {
            for (final String standard : List.of("AdvisedSupport", "ProxyFactory", "ProxyFactoryBean")) {
                if (configuration.getClass() == load("org.springframework.aop.framework." + standard, loader)) {
                    return configuration;
                }
            }
        }
        throw new IllegalStateException("Unverified Advised configuration");
    }

    /** Target class from metadata that cannot create a bean. Never calls getBean or getTarget. */
    private static Class<?> passiveTargetClass(final Object source) throws ReflectiveOperationException {
        final Class<?> sourceType = source.getClass();
        for (final String name : List.of("SingletonTargetSource", "EmptyTargetSource", "HotSwappableTargetSource")) {
            if (sourceType == load("org.springframework.aop.target." + name, sourceType.getClassLoader())) {
                if (name.equals("EmptyTargetSource")) { return (Class<?>) read(source, "targetClass"); }
                final Object target = read(source, "target");
                return target == null ? null : target.getClass();
            }
        }
        // An arbitrary field named target does not establish the source's target semantics.
        if (beanFactoryTarget(source)) {
            final Object cachedTarget = value(sourceType.getDeclaredField("target"), source);
            if (cachedTarget != null) { return cachedTarget.getClass(); }
            final Object factory = value(field(source.getClass(), "beanFactory"), source);
            final String name = (String) value(field(source.getClass(), "targetBeanName"), source);
            if (factory == null || name == null) {
                return null;
            }
            return createdTargetClass(factory, name);
        }
        return null;
    }

    private static boolean scalarTargetFields(final Class<?> type) {
        // Target type alone proves ownership only when every retained field is intrinsically scalar.
        // Do not obtain the target or dispatch target-source/proxy methods to inspect application state.
        for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
            for (final Field member : owner.getDeclaredFields()) {
                final Class<?> valueType = member.getType();
                if (!Modifier.isStatic(member.getModifiers()) && !valueType.isPrimitive()
                    && valueType != String.class && valueType != Class.class && valueType != Boolean.class
                    && valueType != Byte.class && valueType != Short.class && valueType != Integer.class
                    && valueType != Long.class && valueType != Float.class && valueType != Double.class
                    && valueType != Character.class) { return false; }
            }
        }
        return true;
    }

    private static boolean beanFactoryTarget(final Object source) {
        // Only this exact implementation establishes beanFactory/targetBeanName ownership; subclasses can acquire another target.
        return source.getClass() == load("org.springframework.aop.target.LazyInitTargetSource", source.getClass().getClassLoader());
    }

    private static Class<?> createdTargetClass(final Object factory, final String name) throws ReflectiveOperationException {
        final String beanName = name.startsWith("&") ? name.substring(1) : name;
        final Field products = field(factory.getClass(), "factoryBeanObjectCache");
        if (products != null) {
            final Map<?, ?> cachedProducts = (Map<?, ?>) value(products, factory);
            if (cachedProducts != null && cachedProducts.get(beanName) != null) {
                return cachedProducts.get(beanName).getClass();
            }
        }
        if (containsSingleton(factory, name)) {
            return singletonClass(singleton(factory, name));
        }
        if (containsSingleton(factory, "&" + beanName)) {
            return singletonClass(singleton(factory, "&" + beanName));
        }
        return null;
    }

    private static Class<?> singletonClass(final Object existing) {
        if (existing == null) {
            return null;
        }
        if (named(existing.getClass(), "org.springframework.beans.factory.FactoryBean")) {
            // Even getObjectType() can resolve a nested lazy TargetSource and create its target.
            return null;
        }
        return existing.getClass();
    }

    private static boolean containsSingleton(final Object factory, final String name) throws ReflectiveOperationException {
        try {
            return Boolean.TRUE.equals(factory.getClass().getMethod("containsSingleton", String.class).invoke(factory, name));
        } catch (final NoSuchMethodException | java.lang.reflect.InvocationTargetException failure) {
            return false;
        }
    }

    private static Object singleton(final Object factory, final String name) throws ReflectiveOperationException {
        // getSingleton(name) may resolve early-reference factories. Only the completed cache is passive.
        final Object completed = read(factory, "singletonObjects");
        if (completed.getClass() != java.util.concurrent.ConcurrentHashMap.class) {
            throw new IllegalStateException("Unknown completed singleton cache");
        }
        return ((Map<?, ?>) completed).get(name);
    }

    private static boolean proxy(final Class<?> type) {
        return java.lang.reflect.Proxy.isProxyClass(type) || named(type, "org.springframework.cglib.proxy.Factory")
            || named(type, "net.sf.cglib.proxy.Factory") || type.getName().contains("$$")
            || type.getName().contains("$ByteBuddy$");
    }

    private static boolean decorator(final Class<?> type) {
        return named(type, "com.fasterxml.jackson.core.io.InputDecorator")
            || named(type, "tools.jackson.core.io.InputDecorator")
            || named(type, "com.fasterxml.jackson.core.io.OutputDecorator")
            || named(type, "tools.jackson.core.io.OutputDecorator")
            || named(type, "com.fasterxml.jackson.core.util.JsonGeneratorDecorator")
            || named(type, "tools.jackson.core.util.JsonGeneratorDecorator");
    }

    private static boolean relevant(final Class<?> type) {
        return mapper(type) || decorator(type) || named(type, "org.springframework.http.converter.HttpMessageConverter")
            || named(type, "com.fasterxml.jackson.databind.introspect.AnnotatedWithParams")
            || named(type, "tools.jackson.databind.introspect.AnnotatedWithParams")
            || named(type, "com.fasterxml.jackson.databind.util.Converter")
            || named(type, "tools.jackson.databind.util.Converter")
            || Reference.class.isAssignableFrom(type)
            || named(type, "com.fasterxml.jackson.core.JsonFactory")
            || named(type, "tools.jackson.core.TokenStreamFactory")
            || named(type, "com.fasterxml.jackson.core.util.RecyclerPool")
            || named(type, "tools.jackson.core.util.RecyclerPool")
            || named(type, "com.fasterxml.jackson.core.util.BufferRecycler")
            || named(type, "tools.jackson.core.util.BufferRecycler")
            || named(type, "com.fasterxml.jackson.core.ErrorReportConfiguration")
            || named(type, "tools.jackson.core.ErrorReportConfiguration")
            || named(type, "com.fasterxml.jackson.core.JsonGenerator")
            || named(type, "tools.jackson.core.JsonGenerator")
            || named(type, "com.fasterxml.jackson.core.JsonParser")
            || named(type, "tools.jackson.core.JsonParser")
            || named(type, "com.fasterxml.jackson.databind.MappingIterator")
            || named(type, "tools.jackson.databind.MappingIterator")
            || named(type, "com.fasterxml.jackson.databind.ObjectWriter")
            || named(type, "tools.jackson.databind.ObjectWriter")
            || named(type, "com.fasterxml.jackson.databind.SequenceWriter")
            || named(type, "tools.jackson.databind.SequenceWriter")
            || named(type, "com.fasterxml.jackson.databind.ObjectReader")
            || named(type, "tools.jackson.databind.ObjectReader")
            || named(type, "com.fasterxml.jackson.databind.Module")
            || named(type, "tools.jackson.databind.JacksonModule")
            || named(type, "org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter");
    }

    private static boolean mapper(final Class<?> type) {
        return named(type, JACKSON_2) || named(type, JACKSON_3);
    }

    private static boolean named(final Class<?> type, final String name) {
        if (type == null) {
            return false;
        }
        if (type.getName().equals(name) || named(type.getSuperclass(), name)) {
            return true;
        }
        for (final Class<?> contract : type.getInterfaces()) {
            if (named(contract, name)) {
                return true;
            }
        }
        return false;
    }

    private static Class<?> load(final String name, final ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (final ClassNotFoundException absent) {
            return null;
        }
    }

    private static Field field(final Class<?> type, final String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (final NoSuchFieldException absent) {
            }
        }
        return null;
    }

    private static Object value(final Field field, final Object owner) throws IllegalAccessException {
        if (!field.trySetAccessible()) {
            throw new IllegalAccessException(field.toString());
        }
        return field.get(owner);
    }

    private static Object referenceValue(final Object reference) throws ReflectiveOperationException {
        final Field referent = Reference.class.getDeclaredField("referent");
        if (!referent.trySetAccessible()) {
            InstrumentationHolder.get().orElseThrow().redefineModule(Reference.class.getModule(), Set.of(), Map.of(),
                Map.of(Reference.class.getPackageName(), Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())),
                Set.of(), Map.of());
        }
        return value(referent, reference);
    }

    private static Object concurrentDequeHead(final Object deque) throws ReflectiveOperationException {
        final Field head = java.util.concurrent.ConcurrentLinkedDeque.class.getDeclaredField("head");
        if (!head.trySetAccessible()) {
            InstrumentationHolder.get().orElseThrow().redefineModule(head.getDeclaringClass().getModule(), Set.of(), Map.of(),
                Map.of(head.getDeclaringClass().getPackageName(), Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())),
                Set.of(), Map.of());
        }
        return value(head, deque);
    }

    private static Object atomicReferenceValue(final Object reference) throws ReflectiveOperationException {
        final Field referent = AtomicReference.class.getDeclaredField("value");
        if (!referent.trySetAccessible()) {
            InstrumentationHolder.get().orElseThrow().redefineModule(AtomicReference.class.getModule(), Set.of(), Map.of(),
                Map.of(AtomicReference.class.getPackageName(), Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())),
                Set.of(), Map.of());
        }
        return value(referent, reference);
    }

    private static Object optionalValue(final Object optional) throws ReflectiveOperationException {
        final Field referent = Optional.class.getDeclaredField("value");
        if (!referent.trySetAccessible()) {
            InstrumentationHolder.get().orElseThrow().redefineModule(Optional.class.getModule(), Set.of(), Map.of(),
                Map.of(Optional.class.getPackageName(), Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())),
                Set.of(), Map.of());
        }
        return value(referent, optional);
    }

    private static Object propertiesDefaults(final Object properties) throws ReflectiveOperationException {
        final Field defaults = java.util.Properties.class.getDeclaredField("defaults");
        if (!defaults.trySetAccessible()) {
            InstrumentationHolder.get().orElseThrow().redefineModule(java.util.Properties.class.getModule(), Set.of(), Map.of(),
                Map.of(java.util.Properties.class.getPackageName(), Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())),
                Set.of(), Map.of());
        }
        return value(defaults, properties);
    }

    private static Object unmodifiableMapValue(final Object map) throws ReflectiveOperationException {
        final Field backing = map.getClass().getDeclaredField("m");
        if (!backing.trySetAccessible()) {
            InstrumentationHolder.get().orElseThrow().redefineModule(backing.getDeclaringClass().getModule(), Set.of(), Map.of(),
                Map.of(backing.getDeclaringClass().getPackageName(), Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())),
                Set.of(), Map.of());
        }
        return value(backing, map);
    }

    private static Object reportCollectionField(final Object collection, final String name) throws ReflectiveOperationException {
        final Field member = field(collection.getClass(), name);
        if (member == null) { throw new NoSuchFieldException(collection.getClass().getName() + "." + name); }
        if (!member.trySetAccessible()) {
            InstrumentationHolder.get().orElseThrow().redefineModule(member.getDeclaringClass().getModule(), Set.of(), Map.of(),
                Map.of(member.getDeclaringClass().getPackageName(), Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())),
                Set.of(), Map.of());
        }
        return value(member, collection);
    }

    private static Object read(final Class<?> type, final Object owner, final String name)
        throws ReflectiveOperationException {
        final Field field = field(type, name);
        if (field == null) {
            throw new NoSuchFieldException(type.getName() + "." + name);
        }
        return value(field, owner);
    }

    private static Object read(final Object owner, final String name) throws ReflectiveOperationException {
        return read(Objects.requireNonNull(owner, name).getClass(), owner, name);
    }

    private static Object invoke(final Object owner, final String name) throws ReflectiveOperationException {
        return owner.getClass().getMethod(name).invoke(owner);
    }

    private static boolean initialized(final Class<?> type) throws ReflectiveOperationException {
        try {
            final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            final Object unsafe = read(unsafeClass, null, "theUnsafe");
            return !(Boolean) unsafeClass.getMethod("shouldBeInitialized", Class.class).invoke(unsafe, type);
        } catch (final NoSuchMethodException unavailableOnJava25) {
            // Java 25 removed the public query. Ask the VM without running the holder initializer.
            final var instrumentation = InstrumentationHolder.get().orElseThrow();
            final Class<?> unsafeClass = Class.forName("jdk.internal.misc.Unsafe");
            instrumentation.redefineModule(unsafeClass.getModule(), Set.of(), Map.of(),
                Map.of("jdk.internal.misc", Set.of(JacksonEnhancedRedefinitionPolicy.class.getModule())), Set.of(), Map.of());
            try {
                final var lookup = MethodHandles.privateLookupIn(unsafeClass, MethodHandles.lookup());
                final Object unsafe = lookup.findStatic(unsafeClass, "getUnsafe", MethodType.methodType(unsafeClass)).invoke();
                return !(boolean) lookup.findVirtual(unsafeClass, "shouldBeInitialized",
                    MethodType.methodType(boolean.class, Class.class)).invoke(unsafe, type);
            } catch (final Throwable failure) {
                throw new IllegalStateException("Cannot establish Jackson shared mapper initialization", failure);
            }
        }
    }
}
