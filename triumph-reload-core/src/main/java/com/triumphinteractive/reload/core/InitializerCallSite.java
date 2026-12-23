package com.triumphinteractive.reload.core;

import java.util.Map;

/**
 * One call whose target Groovy finds by name at run time.
 *
 * <p>Such a call matters only when its receiver may be the class that initializes, or an instance of it.
 * {@link InitializerRun} decides that, because the receiver can come from another method. The place names
 * below connect the call with the values that reach it.</p>
 *
 * @param id unique name of the call within one analysis
 * @param operation what the call does
 * @param name method or property name, or null when it is computed at run time. A compound assignment names two
 *     operator methods, joined by {@link #OPERATOR_SEPARATOR}
 * @param argument first argument when it is a constant string, an empty string when it is a list index, or
 *     null when it is computed at run time
 * @param own whether the types alone show that the receiver may be the class or an instance
 * @param instance whether the types alone show that the receiver is the class itself or an instance of it
 * @param namedArguments whether a constructor call passes a map, which Groovy hands to the setters
 * @param argumentCount number of arguments, or -1 when it is unknown
 * @param operator whether a Groovy runtime method for an operator makes the call. The receiver can then be any
 *     value, so only one that is followed to the class counts
 */
record InitializerCallSite(String id, Operation operation, String name, String argument, boolean own,
    boolean instance, boolean namedArguments, int argumentCount, boolean operator) {

    enum Operation { INVOKE, READ, WRITE }

    /** Groovy 6 joins the names for {@code a += b} like this: {@code plusAssign}, then {@code plus}. */
    static final char OPERATOR_SEPARATOR = '\0';

    /** Methods that take the name of another member as their first argument. */
    private static final Map<String, Operation> REFLECTIVE = Map.of(
        "invokeMethod", Operation.INVOKE,
        "getProperty", Operation.READ, "getAt", Operation.READ, "getAttribute", Operation.READ,
        "setProperty", Operation.WRITE, "putAt", Operation.WRITE, "setAttribute", Operation.WRITE);

    /** Returns what a method does with the member that its first argument names, or null for other methods. */
    static Operation reflective(final String method) {
        return method == null ? null : REFLECTIVE.get(method);
    }

    boolean constructs() {
        return operation == Operation.INVOKE && ("<init>".equals(name) || "<$constructor$>".equals(name));
    }

    InitializerCallSite withConstants(final String constantName, final String constantArgument) {
        return new InitializerCallSite(id, operation, name == null ? constantName : name,
            argument == null ? constantArgument : argument, own, instance, namedArguments, argumentCount, operator);
    }

    /** Place of the receiver. */
    String receiver() {
        return "receiver:" + id;
    }

    /** Place of every argument. */
    String arguments() {
        return "arguments:" + id;
    }

    /** Place of the value that the call returns. */
    String result() {
        return "result:" + id;
    }
}
