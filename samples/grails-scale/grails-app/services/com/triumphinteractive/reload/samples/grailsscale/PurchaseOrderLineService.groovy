package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(PurchaseOrderLine)
interface PurchaseOrderLineService {
    PurchaseOrderLine get(Serializable id)
    List<PurchaseOrderLine> list(Map args)
    Number count()
    void delete(Serializable id)
    PurchaseOrderLine save(PurchaseOrderLine purchaseOrderLine)
    List<PurchaseOrderLine> findAllByStatus(String status)
}
