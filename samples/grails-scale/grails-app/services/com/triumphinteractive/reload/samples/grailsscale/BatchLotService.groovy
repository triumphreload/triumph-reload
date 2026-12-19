package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(BatchLot)
interface BatchLotService {
    BatchLot get(Serializable id)
    List<BatchLot> list(Map args)
    Number count()
    void delete(Serializable id)
    BatchLot save(BatchLot batchLot)
    List<BatchLot> findAllByStatus(String status)
}
