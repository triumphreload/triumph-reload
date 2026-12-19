package com.triumphinteractive.reload.spring.fixtures;

/** Non-public overrides in another package must remain accessible through the public FreeMarker contracts. */
public final class HiddenFreeMarkerConfigurers {
    private HiddenFreeMarkerConfigurers() {
    }

    public static org.springframework.web.servlet.view.freemarker.FreeMarkerConfigurer mvc() {
        return new org.springframework.web.servlet.view.freemarker.FreeMarkerConfigurer() {
            @Override
            public freemarker.template.Configuration getConfiguration() {
                return super.getConfiguration();
            }
        };
    }

    public static org.springframework.web.reactive.result.view.freemarker.FreeMarkerConfigurer reactive() {
        return new org.springframework.web.reactive.result.view.freemarker.FreeMarkerConfigurer() {
            @Override
            public freemarker.template.Configuration getConfiguration() {
                return super.getConfiguration();
            }
        };
    }
}
