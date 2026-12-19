package com.triumphinteractive.reload.samples.grailsscale

import java.beans.Introspector

class HomeController {

    def index() {
        def resources = ScaleArtefacts.NAMES.collect { String name ->
            String controller = Introspector.decapitalize(name)
            def service = grailsApplication.mainContext.getBean(controller + 'Service')
            [name: name, controller: controller, count: service.count()]
        }
        [resources: resources]
    }
}
