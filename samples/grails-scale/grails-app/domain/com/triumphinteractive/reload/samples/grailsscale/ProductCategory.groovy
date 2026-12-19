package com.triumphinteractive.reload.samples.grailsscale

class ProductCategory {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
