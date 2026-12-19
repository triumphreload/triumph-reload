package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(PriceList)
interface PriceListService {
    PriceList get(Serializable id)
    List<PriceList> list(Map args)
    Number count()
    void delete(Serializable id)
    PriceList save(PriceList priceList)
    List<PriceList> findAllByStatus(String status)
}
