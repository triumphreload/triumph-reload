package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(AuditEvent)
interface AuditEventService {
    AuditEvent get(Serializable id)
    List<AuditEvent> list(Map args)
    Number count()
    void delete(Serializable id)
    AuditEvent save(AuditEvent auditEvent)
    List<AuditEvent> findAllByStatus(String status)
}
