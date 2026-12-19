package com.triumphinteractive.reload.samples.grailsscale

class PriceListItem {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [priceList: PriceList]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
