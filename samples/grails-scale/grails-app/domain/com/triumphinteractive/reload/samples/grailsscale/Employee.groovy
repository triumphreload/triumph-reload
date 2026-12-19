package com.triumphinteractive.reload.samples.grailsscale

class Employee {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [department: Department]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
