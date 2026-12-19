package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Carrier)
interface CarrierService {
    Carrier get(Serializable id)
    List<Carrier> list(Map args)
    Number count()
    void delete(Serializable id)
    Carrier save(Carrier carrier)
    List<Carrier> findAllByStatus(String status)
}
