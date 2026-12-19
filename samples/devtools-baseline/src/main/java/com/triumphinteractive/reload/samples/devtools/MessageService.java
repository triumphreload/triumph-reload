package com.triumphinteractive.reload.samples.devtools;

import org.springframework.stereotype.Service;

/** Supplies the editable message returned by the DevTools baseline. */
@Service
public class MessageService {
    /**
     * Returns the current sample message.
     *
     * @return a non-null message literal
     */
    public String message() {
        return "devtools-v1";
    }
}
