package com.triumphinteractive.reload.verify;

public class Target {

    private final String origin = "constructed-before-any-redefinition";

    private final String addedField = "this field did not exist in v1";

    public String greet() {
        return addedField;
    }

    public String origin() {
        return origin;
    }
}
