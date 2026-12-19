package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Attachment)
interface AttachmentService {
    Attachment get(Serializable id)
    List<Attachment> list(Map args)
    Number count()
    void delete(Serializable id)
    Attachment save(Attachment attachment)
    List<Attachment> findAllByStatus(String status)
}
