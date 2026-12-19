package com.triumphinteractive.reload.spring;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;

final class SpringMvcMemberChanges {
    private static final String PREFIX = "Lorg/springframework/web/bind/annotation/";
    private static final Set<String> METHODS = Set.of("RequestMapping", "GetMapping", "PostMapping", "PutMapping",
        "DeleteMapping", "PatchMapping", "ResponseBody", "ResponseStatus", "CrossOrigin");
    private static final Set<String> PARAMETERS = Set.of("RequestParam", "PathVariable", "RequestBody", "RequestHeader",
        "CookieValue", "MatrixVariable", "RequestPart", "RequestAttribute", "SessionAttribute");

    private SpringMvcMemberChanges() { }

    static boolean allows(final ClassShape before, final ClassShape after) {
        return allows(before, after, null);
    }

    static boolean allows(final ClassShape before, final ClassShape after, final Class<?> loaded) {
        if (!withoutMembers(before).equals(withoutMembers(after))) {
            return false;
        }
        final List<MemberShape> fields = difference(before.fields(), after.fields());
        fields.addAll(difference(after.fields(), before.fields()));
        final List<MemberShape> methods = difference(before.methods(), after.methods());
        methods.addAll(difference(after.methods(), before.methods()));
        return (!fields.isEmpty() || !methods.isEmpty())
            && fields.stream().allMatch(member -> member.annotations().isEmpty()
                && member.declarationMetadata().stream().noneMatch(SpringMvcMemberChanges::annotationMetadata))
            && methods.stream().allMatch(SpringMvcMemberChanges::safeMethod)
            && existingHandlersUnchanged(before, after, loaded);
    }

    // In-flight requests can republish old Method and MethodParameter metadata into Spring caches.
    // Only a newly added handler has no old reflective identity that can race discovery.
    private static boolean existingHandlersUnchanged(
        final ClassShape before, final ClassShape after, final Class<?> loaded
    ) {
        for (final MemberShape previous : before.methods()) {
            final MemberShape current = after.methods().stream()
                .filter(method -> previous.name().equals(method.name())
                    && previous.descriptor().equals(method.descriptor()))
                .findFirst()
                .orElse(null);
            if (visibleHandler(previous) || hierarchyHandler(loaded, previous.name(), previous.descriptor())) {
                if (!previous.equals(current)) {
                    return false;
                }
                continue;
            }
            if (current != null && annotatedChange(previous, current)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hierarchyHandler(final Class<?> type, final String name, final String descriptor) {
        if (type == null || type == Object.class) {
            return false;
        }
        if (declaredHandler(type, name, descriptor)) {
            return true;
        }
        if (hierarchyHandler(type.getSuperclass(), name, descriptor)) {
            return true;
        }
        for (final Class<?> iface : type.getInterfaces()) {
            if (hierarchyHandler(iface, name, descriptor)) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaredHandler(final Class<?> type, final String name, final String descriptor) {
        for (final Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name) || !methodDescriptor(method).equals(descriptor)) {
                continue;
            }
            if (mvcAnnotations(method.getAnnotations(), METHODS) || parameterMvcAnnotations(method)) {
                return true;
            }
        }
        return false;
    }

    private static boolean parameterMvcAnnotations(final Method method) {
        for (final java.lang.annotation.Annotation[] parameters : method.getParameterAnnotations()) {
            if (mvcAnnotations(parameters, PARAMETERS)) {
                return true;
            }
        }
        return false;
    }

    private static boolean mvcAnnotations(
        final java.lang.annotation.Annotation[] annotations, final Set<String> names
    ) {
        for (final java.lang.annotation.Annotation annotation : annotations) {
            if (allowed("L" + annotation.annotationType().getName().replace('.', '/') + ";", names)) {
                return true;
            }
        }
        return false;
    }

    private static String methodDescriptor(final Method method) {
        final StringBuilder descriptor = new StringBuilder("(");
        for (final Class<?> parameter : method.getParameterTypes()) {
            descriptor.append(typeDescriptor(parameter));
        }
        return descriptor.append(')').append(typeDescriptor(method.getReturnType())).toString();
    }

    private static String typeDescriptor(final Class<?> type) {
        if (type.isArray()) {
            return type.getName().replace('.', '/');
        }
        if (!type.isPrimitive()) {
            return "L" + type.getName().replace('.', '/') + ";";
        }
        if (type == boolean.class) {
            return "Z";
        }
        if (type == byte.class) {
            return "B";
        }
        if (type == char.class) {
            return "C";
        }
        if (type == short.class) {
            return "S";
        }
        if (type == int.class) {
            return "I";
        }
        if (type == long.class) {
            return "J";
        }
        if (type == float.class) {
            return "F";
        }
        if (type == double.class) {
            return "D";
        }
        return "V";
    }

    private static boolean visibleHandler(final MemberShape member) {
        return !member.annotations().isEmpty()
            || member.declarationMetadata().stream().anyMatch(SpringMvcMemberChanges::annotationMetadata);
    }

    private static boolean annotatedChange(final MemberShape previous, final MemberShape current) {
        return !previous.annotations().equals(current.annotations())
            || !annotationMetadataOf(previous).equals(annotationMetadataOf(current));
    }

    private static List<String> annotationMetadataOf(final MemberShape member) {
        return member.declarationMetadata().stream().filter(SpringMvcMemberChanges::annotationMetadata).toList();
    }

    private static boolean safeMethod(final MemberShape member) {
        if (member.name().startsWith("<")) {
            return member.annotations().isEmpty()
                && member.declarationMetadata().stream().noneMatch(SpringMvcMemberChanges::annotationMetadata);
        }
        return member.annotations().stream().allMatch(annotation -> allowed(annotation, METHODS))
            && member.declarationMetadata().stream().allMatch(metadata -> {
                if (metadata.startsWith("type-annotation#")) {
                    return false;
                }
                if (metadata.startsWith("parameter-annotation#")) {
                    final List<String> values = decode(metadata, "parameter-annotation#3:", 3);
                    return values.size() == 3 && allowed(values.get(2), PARAMETERS);
                }
                if (metadata.startsWith("annotation#")) {
                    final List<String> values = decode(metadata, "annotation#2:", 2);
                    return values.size() == 2 && allowed(values.get(1), METHODS);
                }
                return true;
            });
    }

    private static boolean annotationMetadata(final String value) {
        return value.startsWith("annotation#") || value.startsWith("parameter-annotation#")
            || value.startsWith("type-annotation#");
    }

    private static boolean allowed(final String annotation, final Set<String> names) {
        return names.stream().anyMatch(name -> annotation.equals(PREFIX + name + ";")
            || annotation.startsWith(PREFIX + name + ";{"));
    }

    private static List<String> decode(final String encoded, final String prefix, final int count) {
        if (!encoded.startsWith(prefix)) {
            return List.of();
        }
        final List<String> values = new ArrayList<>();
        int offset = prefix.length();
        try {
            for (int index = 0; index < count; index++) {
                final int colon = encoded.indexOf(':', offset);
                final int length = Integer.parseInt(encoded.substring(offset, colon));
                offset = colon + 1;
                values.add(encoded.substring(offset, offset + length));
                offset += length;
            }
            return offset == encoded.length() ? values : List.of();
        } catch (final IndexOutOfBoundsException | NumberFormatException malformed) {
            return List.of();
        }
    }

    private static ClassShape withoutMembers(final ClassShape shape) {
        return new ClassShape(shape.internalName(), shape.superName(), shape.interfaces(), shape.accessFlags(),
            List.of(), List.of(), shape.classAnnotations(), shape.nestHost(), shape.nestMembers(),
            shape.permittedSubclasses(), shape.recordComponents(), shape.declarationMetadata());
    }

    private static List<MemberShape> difference(final List<MemberShape> left, final List<MemberShape> right) {
        final List<MemberShape> result = new ArrayList<>(left);
        result.removeAll(right);
        return result;
    }
}
