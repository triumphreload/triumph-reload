package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(PurchaseOrder)
interface PurchaseOrderService {
    PurchaseOrder get(Serializable id)
    List<PurchaseOrder> list(Map args)
    Number count()
    void delete(Serializable id)
    PurchaseOrder save(PurchaseOrder purchaseOrder)
    List<PurchaseOrder> findAllByStatus(String status)
}
