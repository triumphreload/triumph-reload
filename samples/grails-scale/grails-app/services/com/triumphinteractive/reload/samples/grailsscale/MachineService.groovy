package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Machine)
interface MachineService {
    Machine get(Serializable id)
    List<Machine> list(Map args)
    Number count()
    void delete(Serializable id)
    Machine save(Machine machine)
    List<Machine> findAllByStatus(String status)
}
