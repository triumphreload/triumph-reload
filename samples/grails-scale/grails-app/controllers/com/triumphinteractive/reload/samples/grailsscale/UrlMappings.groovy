package com.triumphinteractive.reload.samples.grailsscale

class UrlMappings {
    static mappings = {
        "/"(controller: "home", action: "index")
        "/probe"(controller: "probe", action: "index")
        "/probe/domain"(controller: "probe", action: "domain")
        "/probe/gsp"(controller: "probe", action: "gsp")
        "/probe/taglib"(controller: "probe", action: "taglib")
        "/probe/i18n"(controller: "probe", action: "i18n")
        "/$controller/$action?/$id?(.$format)?" {
            constraints {
            }
        }
    }
}
