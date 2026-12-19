package com.triumphinteractive.reload.samples.grailsscale

class InventoryItem {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [warehouse: Warehouse]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
