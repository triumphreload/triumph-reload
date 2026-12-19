package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(SalesOrderLine)
interface SalesOrderLineService {
    SalesOrderLine get(Serializable id)
    List<SalesOrderLine> list(Map args)
    Number count()
    void delete(Serializable id)
    SalesOrderLine save(SalesOrderLine salesOrderLine)
    List<SalesOrderLine> findAllByStatus(String status)
}
