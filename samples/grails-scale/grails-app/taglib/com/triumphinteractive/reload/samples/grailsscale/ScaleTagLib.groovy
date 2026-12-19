package com.triumphinteractive.reload.samples.grailsscale

class ScaleTagLib {
    static namespace = 'scale'
    static returnObjectForTags = ['evidence']

    def evidence = { attrs ->
        'taglib-v1'
    }
}
