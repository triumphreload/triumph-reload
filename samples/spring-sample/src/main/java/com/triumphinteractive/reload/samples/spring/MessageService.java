package com.triumphinteractive.reload.samples.spring;

import org.springframework.stereotype.Service;

/** Supplies the editable message returned by the sample HTTP endpoint. */
@Service
public class MessageService {
    /**
     * Returns the current sample message.
     *
     * @return a non-null versioned message
     */
    public String message() {
        return "spring-v1";
    }
}