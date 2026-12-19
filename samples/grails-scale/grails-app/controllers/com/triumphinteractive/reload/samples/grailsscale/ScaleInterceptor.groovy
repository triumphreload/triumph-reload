package com.triumphinteractive.reload.samples.grailsscale

class ScaleInterceptor {

    ScaleInterceptor() {
        match(uri: '/probe/**')
    }

    boolean before() {
        request.setAttribute('evidence', 'interceptor-v1')
        true
    }

    boolean after() {
        true
    }

    void afterView() {
    }
}
