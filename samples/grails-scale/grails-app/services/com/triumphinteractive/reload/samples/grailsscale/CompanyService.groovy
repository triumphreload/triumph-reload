package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Company)
interface CompanyService {
    Company get(Serializable id)
    List<Company> list(Map args)
    Number count()
    void delete(Serializable id)
    Company save(Company company)
    List<Company> findAllByStatus(String status)
}
