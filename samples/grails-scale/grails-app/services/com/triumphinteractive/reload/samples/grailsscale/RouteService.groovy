package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Route)
interface RouteService {
    Route get(Serializable id)
    List<Route> list(Map args)
    Number count()
    void delete(Serializable id)
    Route save(Route route)
    List<Route> findAllByStatus(String status)
}
