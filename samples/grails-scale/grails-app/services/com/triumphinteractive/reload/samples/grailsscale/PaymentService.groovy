package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Payment)
interface PaymentService {
    Payment get(Serializable id)
    List<Payment> list(Map args)
    Number count()
    void delete(Serializable id)
    Payment save(Payment payment)
    List<Payment> findAllByStatus(String status)
}
