package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(ShipmentLine)
interface ShipmentLineService {
    ShipmentLine get(Serializable id)
    List<ShipmentLine> list(Map args)
    Number count()
    void delete(Serializable id)
    ShipmentLine save(ShipmentLine shipmentLine)
    List<ShipmentLine> findAllByStatus(String status)
}
