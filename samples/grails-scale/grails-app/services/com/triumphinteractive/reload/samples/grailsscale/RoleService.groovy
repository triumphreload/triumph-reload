package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Role)
interface RoleService {
    Role get(Serializable id)
    List<Role> list(Map args)
    Number count()
    void delete(Serializable id)
    Role save(Role role)
    List<Role> findAllByStatus(String status)
}
