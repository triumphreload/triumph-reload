package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Notification)
interface NotificationService {
    Notification get(Serializable id)
    List<Notification> list(Map args)
    Number count()
    void delete(Serializable id)
    Notification save(Notification notification)
    List<Notification> findAllByStatus(String status)
}
