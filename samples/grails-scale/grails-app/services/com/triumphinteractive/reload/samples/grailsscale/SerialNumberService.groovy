package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(SerialNumber)
interface SerialNumberService {
    SerialNumber get(Serializable id)
    List<SerialNumber> list(Map args)
    Number count()
    void delete(Serializable id)
    SerialNumber save(SerialNumber serialNumber)
    List<SerialNumber> findAllByStatus(String status)
}
