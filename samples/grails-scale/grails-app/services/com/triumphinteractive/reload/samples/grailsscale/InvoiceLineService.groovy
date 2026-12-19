package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(InvoiceLine)
interface InvoiceLineService {
    InvoiceLine get(Serializable id)
    List<InvoiceLine> list(Map args)
    Number count()
    void delete(Serializable id)
    InvoiceLine save(InvoiceLine invoiceLine)
    List<InvoiceLine> findAllByStatus(String status)
}
