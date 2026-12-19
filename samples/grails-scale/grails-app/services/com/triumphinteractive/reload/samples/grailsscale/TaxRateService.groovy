package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(TaxRate)
interface TaxRateService {
    TaxRate get(Serializable id)
    List<TaxRate> list(Map args)
    Number count()
    void delete(Serializable id)
    TaxRate save(TaxRate taxRate)
    List<TaxRate> findAllByStatus(String status)
}
