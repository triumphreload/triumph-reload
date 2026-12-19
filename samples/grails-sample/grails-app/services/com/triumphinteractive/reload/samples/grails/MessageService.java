package com.triumphinteractive.reload.samples.grails;

import org.springframework.stereotype.Service;

/** Supplies the response edited during live Grails reload verification. */
@Service
public class MessageService {
    /**
     * Returns the current sample message.
     *
     * @return a non-null versioned message
     */
    public String message() {
        return "grails-v1";
    }
}