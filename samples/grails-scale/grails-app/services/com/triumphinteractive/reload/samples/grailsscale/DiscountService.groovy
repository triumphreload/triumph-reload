package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Discount)
interface DiscountService {
    Discount get(Serializable id)
    List<Discount> list(Map args)
    Number count()
    void delete(Serializable id)
    Discount save(Discount discount)
    List<Discount> findAllByStatus(String status)
}
