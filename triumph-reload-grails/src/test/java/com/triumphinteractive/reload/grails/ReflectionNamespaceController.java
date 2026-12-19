package com.triumphinteractive.reload.grails;

import java.util.ArrayList;
import java.util.List;
import org.springframework.util.ReflectionUtils;

public class ReflectionNamespaceController {
    public static final List<String> calls = new ArrayList<>();

    public static String getDefaultAction() {
        return "index";
    }

    public static String getNamespace() {
        calls.add("getNamespace");
        return (String) ReflectionUtils.invokeMethod(
            ReflectionUtils.findMethod(ReflectionNamespaceController.class, "evidence"), null);
    }

    public static String evidence() {
        return "new";
    }

    @Override
    public String toString() {
        calls.add("toString");
        return "reflection-namespace";
    }
}
