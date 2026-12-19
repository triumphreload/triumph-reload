package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(InventoryItem)
interface InventoryItemService {
    InventoryItem get(Serializable id)
    List<InventoryItem> list(Map args)
    Number count()
    void delete(Serializable id)
    InventoryItem save(InventoryItem inventoryItem)
    List<InventoryItem> findAllByStatus(String status)
}
