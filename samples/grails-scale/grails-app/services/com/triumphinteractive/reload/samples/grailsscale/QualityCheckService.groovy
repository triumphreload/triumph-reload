package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(QualityCheck)
interface QualityCheckService {
    QualityCheck get(Serializable id)
    List<QualityCheck> list(Map args)
    Number count()
    void delete(Serializable id)
    QualityCheck save(QualityCheck qualityCheck)
    List<QualityCheck> findAllByStatus(String status)
}
