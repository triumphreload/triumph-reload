package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(WorkOrder)
interface WorkOrderService {
    WorkOrder get(Serializable id)
    List<WorkOrder> list(Map args)
    Number count()
    void delete(Serializable id)
    WorkOrder save(WorkOrder workOrder)
    List<WorkOrder> findAllByStatus(String status)
}
