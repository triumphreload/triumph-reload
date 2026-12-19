package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Permission)
interface PermissionService {
    Permission get(Serializable id)
    List<Permission> list(Map args)
    Number count()
    void delete(Serializable id)
    Permission save(Permission permission)
    List<Permission> findAllByStatus(String status)
}
