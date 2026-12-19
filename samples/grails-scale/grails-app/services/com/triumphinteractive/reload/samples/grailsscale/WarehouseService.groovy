package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Warehouse)
interface WarehouseService {
    Warehouse get(Serializable id)
    List<Warehouse> list(Map args)
    Number count()
    void delete(Serializable id)
    Warehouse save(Warehouse warehouse)
    List<Warehouse> findAllByStatus(String status)
}
