package com.triumphinteractive.reload.samples.grails

class ReloadProbe {
    String name

    static String evidence() {
        'gorm-v1'
    }

    static constraints = {
        name blank: false
    }
}
