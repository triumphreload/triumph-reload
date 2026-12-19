package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(TimeEntry)
interface TimeEntryService {
    TimeEntry get(Serializable id)
    List<TimeEntry> list(Map args)
    Number count()
    void delete(Serializable id)
    TimeEntry save(TimeEntry timeEntry)
    List<TimeEntry> findAllByStatus(String status)
}
