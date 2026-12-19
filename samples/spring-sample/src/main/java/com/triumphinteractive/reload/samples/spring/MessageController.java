package com.triumphinteractive.reload.samples.spring;

import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Exposes the reloadable message and a lightweight health endpoint. */
@RestController
public class MessageController {
    private final MessageService messageService;

    /**
     * Creates the message endpoint.
     *
     * @param messageService reloadable message service
     */
    public MessageController(final MessageService messageService) {
        this.messageService = Objects.requireNonNull(messageService, "messageService");
    }

    /**
     * Returns the current reloadable message.
     *
     * @return a non-null message
     */
    @GetMapping("/")
    public String message() {
        return messageService.message();
    }

    /**
     * Reports the process, injected service identity, and current reloadable message.
     *
     * @return a semicolon-delimited Tier 1.5 observation
     */
    @GetMapping("/tier15")
    public String tier15() {
        return "pid=" + ProcessHandle.current().pid()
            + ";identity=" + System.identityHashCode(messageService)
            + ";message=" + messageService.message();
    }

    /** Reports this controller's identity and reloadable controller behavior. */
    @GetMapping("/tier15-controller")
    public String tier15Controller() {
        return "pid=" + ProcessHandle.current().pid()
            + ";identity=" + System.identityHashCode(this)
            + ";message=" + controllerMessage();
    }

    /** Returns the controller-owned baseline used by the enhanced-redefinition proof. */
    public String controllerMessage() {
        return "spring-v1";
    }

    /**
     * Reports that the sample web context is serving requests.
     *
     * @return {@code ok}
     */
    @GetMapping("/health")
    public String health() {
        return "ok";
    }
}
