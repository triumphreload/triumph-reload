package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(ReportJob)
interface ReportJobService {
    ReportJob get(Serializable id)
    List<ReportJob> list(Map args)
    Number count()
    void delete(Serializable id)
    ReportJob save(ReportJob reportJob)
    List<ReportJob> findAllByStatus(String status)
}
