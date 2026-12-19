package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(NoteEntry)
interface NoteEntryService {
    NoteEntry get(Serializable id)
    List<NoteEntry> list(Map args)
    Number count()
    void delete(Serializable id)
    NoteEntry save(NoteEntry noteEntry)
    List<NoteEntry> findAllByStatus(String status)
}
