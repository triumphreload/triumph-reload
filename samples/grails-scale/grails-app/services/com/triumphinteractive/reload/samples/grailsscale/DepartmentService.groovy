package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Department)
interface DepartmentService {
    Department get(Serializable id)
    List<Department> list(Map args)
    Number count()
    void delete(Serializable id)
    Department save(Department department)
    List<Department> findAllByStatus(String status)
}
