package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Contact)
interface ContactService {
    Contact get(Serializable id)
    List<Contact> list(Map args)
    Number count()
    void delete(Serializable id)
    Contact save(Contact contact)
    List<Contact> findAllByStatus(String status)
}
