package com.triumphinteractive.reload.samples.grailsscale

class InvoiceLine {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [invoice: Invoice]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
