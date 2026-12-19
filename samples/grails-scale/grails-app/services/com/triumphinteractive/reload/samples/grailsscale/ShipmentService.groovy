package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Shipment)
interface ShipmentService {
    Shipment get(Serializable id)
    List<Shipment> list(Map args)
    Number count()
    void delete(Serializable id)
    Shipment save(Shipment shipment)
    List<Shipment> findAllByStatus(String status)
}
