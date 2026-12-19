package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Customer)
abstract class CustomerService {
    abstract Customer get(Serializable id)
    abstract List<Customer> list(Map args)
    abstract Number count()
    abstract void delete(Serializable id)
    abstract Customer save(Customer customer)
    abstract List<Customer> findAllByStatus(String status)

    String evidence() {
        'scale-v1'
    }
}
