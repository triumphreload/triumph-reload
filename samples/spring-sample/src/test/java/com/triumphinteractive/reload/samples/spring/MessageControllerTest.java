package com.triumphinteractive.reload.samples.spring;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MessageControllerTest {
    @Test
    void tier15FormatsProcessBeanIdentityAndMessage() {
        final MessageService service = new MessageService();
        final MessageController controller = new MessageController(service);

        assertThat(controller.tier15()).isEqualTo(
            "pid=" + ProcessHandle.current().pid()
                + ";identity=" + System.identityHashCode(service)
                + ";message=spring-v1");
    }

    @Test
    void tier15KeepsTheInjectedSingletonIdentityStable() {
        final MessageService service = new MessageService();
        final MessageController controller = new MessageController(service);

        assertThat(controller.tier15())
            .contains("identity=" + System.identityHashCode(service));
    }

    @Test
    void tier15ControllerFormatsProcessControllerIdentityAndMessage() {
        final MessageController controller = new MessageController(new MessageService());

        assertThat(controller.tier15Controller()).isEqualTo(
            "pid=" + ProcessHandle.current().pid()
                + ";identity=" + System.identityHashCode(controller)
                + ";message=spring-v1");
    }
}
