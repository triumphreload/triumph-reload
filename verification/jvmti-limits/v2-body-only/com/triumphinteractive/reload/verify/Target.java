package com.triumphinteractive.reload.verify;

public class Target {

    private final String origin = "constructed-before-any-redefinition";

    public String greet() {
        return "v2-body-changed";
    }

    public String origin() {
        return origin;
    }
}
