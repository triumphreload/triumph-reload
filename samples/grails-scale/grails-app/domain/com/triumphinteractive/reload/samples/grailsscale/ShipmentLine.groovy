package com.triumphinteractive.reload.samples.grailsscale

class ShipmentLine {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [shipment: Shipment]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
