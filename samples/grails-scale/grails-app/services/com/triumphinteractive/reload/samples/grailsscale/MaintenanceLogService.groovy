package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(MaintenanceLog)
interface MaintenanceLogService {
    MaintenanceLog get(Serializable id)
    List<MaintenanceLog> list(Map args)
    Number count()
    void delete(Serializable id)
    MaintenanceLog save(MaintenanceLog maintenanceLog)
    List<MaintenanceLog> findAllByStatus(String status)
}
