package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.Validateable

class NameCommand implements Validateable {
    String name

    static constraints = {
        name maxSize: 5
    }
}
