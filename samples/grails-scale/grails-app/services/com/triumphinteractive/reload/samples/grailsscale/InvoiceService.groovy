package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Invoice)
interface InvoiceService {
    Invoice get(Serializable id)
    List<Invoice> list(Map args)
    Number count()
    void delete(Serializable id)
    Invoice save(Invoice invoice)
    List<Invoice> findAllByStatus(String status)
}
