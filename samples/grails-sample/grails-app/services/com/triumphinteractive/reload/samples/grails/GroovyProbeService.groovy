package com.triumphinteractive.reload.samples.grails

import org.springframework.stereotype.Service

@Service('groovyProbeService')
class GroovyProbeService {
    String message() {
        return 'groovy-v1'
    }
}
