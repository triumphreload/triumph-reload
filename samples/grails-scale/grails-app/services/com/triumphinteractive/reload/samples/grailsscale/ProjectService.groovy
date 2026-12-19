package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Project)
interface ProjectService {
    Project get(Serializable id)
    List<Project> list(Map args)
    Number count()
    void delete(Serializable id)
    Project save(Project project)
    List<Project> findAllByStatus(String status)
}
