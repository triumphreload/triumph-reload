package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Employee)
interface EmployeeService {
    Employee get(Serializable id)
    List<Employee> list(Map args)
    Number count()
    void delete(Serializable id)
    Employee save(Employee employee)
    List<Employee> findAllByStatus(String status)
}
