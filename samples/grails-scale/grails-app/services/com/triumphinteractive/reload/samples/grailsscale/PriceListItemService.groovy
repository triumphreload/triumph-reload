package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(PriceListItem)
interface PriceListItemService {
    PriceListItem get(Serializable id)
    List<PriceListItem> list(Map args)
    Number count()
    void delete(Serializable id)
    PriceListItem save(PriceListItem priceListItem)
    List<PriceListItem> findAllByStatus(String status)
}
