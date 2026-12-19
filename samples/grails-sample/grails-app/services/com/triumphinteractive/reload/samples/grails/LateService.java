package com.triumphinteractive.reload.samples.grails;

import org.springframework.stereotype.Service;

/** Service created after the Grails sample has already started. */
@Service
public class LateService {
    /**
     * Returns proof that Grails discovered this newly compiled artefact.
     *
     * @return a non-null tier 2 verification message
     */
    public String message() {
        return "LateService created while Grails was already running";
    }
}
