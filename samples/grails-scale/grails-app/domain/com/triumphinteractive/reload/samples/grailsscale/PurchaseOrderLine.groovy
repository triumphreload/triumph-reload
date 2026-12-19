package com.triumphinteractive.reload.samples.grailsscale

class PurchaseOrderLine {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [purchaseOrder: PurchaseOrder]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
