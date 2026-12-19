package com.triumphinteractive.reload.samples.grailsscale

class SalesOrderLine {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [salesOrder: SalesOrder]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
