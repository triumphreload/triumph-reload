package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(WorkOrderStep)
interface WorkOrderStepService {
    WorkOrderStep get(Serializable id)
    List<WorkOrderStep> list(Map args)
    Number count()
    void delete(Serializable id)
    WorkOrderStep save(WorkOrderStep workOrderStep)
    List<WorkOrderStep> findAllByStatus(String status)
}
