package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Contract)
interface ContractService {
    Contract get(Serializable id)
    List<Contract> list(Map args)
    Number count()
    void delete(Serializable id)
    Contract save(Contract contract)
    List<Contract> findAllByStatus(String status)
}
