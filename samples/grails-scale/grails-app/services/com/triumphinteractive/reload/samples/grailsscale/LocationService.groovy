package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Location)
interface LocationService {
    Location get(Serializable id)
    List<Location> list(Map args)
    Number count()
    void delete(Serializable id)
    Location save(Location location)
    List<Location> findAllByStatus(String status)
}
