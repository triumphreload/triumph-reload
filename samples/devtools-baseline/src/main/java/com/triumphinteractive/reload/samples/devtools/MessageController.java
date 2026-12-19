package com.triumphinteractive.reload.samples.devtools;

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
     * Reports that the baseline web context is serving requests.
     *
     * @return {@code ok}
     */
    @GetMapping("/health")
    public String health() {
        return "ok";
    }
}
