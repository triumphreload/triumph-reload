package com.triumphinteractive.reload.samples.grails;

import grails.gsp.TagLib;
import groovy.lang.Closure;
import groovy.lang.GroovyObjectSupport;
import java.util.List;
import java.util.Map;

/** Java TagLib fixture used to characterize Grails artefact registration and structural reloads. */
@TagLib
public final class ProbeTagLib extends GroovyObjectSupport {
    public static String namespace = "triumph";

    /**
     * Grails GSP uses the tag return value only when the tag is listed here. Direct
     * {@code invokeMethod("evidence")} still receives that same return value.
     */
    public static List<String> returnObjectForTags = List.of("evidence");

    public final Closure<String> evidence = new Closure<String>(this) {
        public String doCall(final Map<?, ?> attributes) {
            return message();
        }
    };

    public String message() {
        return "taglib-v1";
    }
}
