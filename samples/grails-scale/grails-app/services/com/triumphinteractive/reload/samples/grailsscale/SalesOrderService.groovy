package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(SalesOrder)
interface SalesOrderService {
    SalesOrder get(Serializable id)
    List<SalesOrder> list(Map args)
    Number count()
    void delete(Serializable id)
    SalesOrder save(SalesOrder salesOrder)
    List<SalesOrder> findAllByStatus(String status)
}
