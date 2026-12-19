package com.triumphinteractive.reload.samples.grails;

import org.apache.grails.core.cli.ApplicationCommand;
import org.apache.grails.core.cli.ExecutionContext;
import org.springframework.context.ConfigurableApplicationContext;

public final class EvidenceCommand implements ApplicationCommand {
    private ConfigurableApplicationContext applicationContext;

    @Override
    public String getName() {
        return "evidence";
    }

    @Override
    public String getDescription() {
        return "Reports command registration evidence.";
    }

    @Override
    public boolean handle(final ExecutionContext executionContext) {
        return true;
    }

    @Override
    public ConfigurableApplicationContext getApplicationContext() {
        return applicationContext;
    }

    @Override
    public void setApplicationContext(final ConfigurableApplicationContext context) {
        applicationContext = context;
    }

    public String evidence() {
        return "command-v1";
    }
}
