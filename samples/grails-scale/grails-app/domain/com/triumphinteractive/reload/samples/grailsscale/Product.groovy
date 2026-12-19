package com.triumphinteractive.reload.samples.grailsscale

class Product {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [productCategory: ProductCategory]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
