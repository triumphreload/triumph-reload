package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Supplier)
interface SupplierService {
    Supplier get(Serializable id)
    List<Supplier> list(Map args)
    Number count()
    void delete(Serializable id)
    Supplier save(Supplier supplier)
    List<Supplier> findAllByStatus(String status)
}
