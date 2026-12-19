package com.triumphinteractive.reload.samples.grailsscale

class WorkOrderStep {
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated

    static belongsTo = [workOrder: WorkOrder]

    static constraints = {
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }
}
