package com.triumphinteractive.reload.verify;

public class Target {

    private final String origin = "constructed-before-any-redefinition";

    public String greet() {
        return "v3";
    }

    public String origin() {
        return origin;
    }

    public String addedMethod() {
        return "this method did not exist in v1";
    }
}
