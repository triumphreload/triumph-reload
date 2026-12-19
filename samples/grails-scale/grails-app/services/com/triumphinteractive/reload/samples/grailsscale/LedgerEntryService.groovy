package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(LedgerEntry)
interface LedgerEntryService {
    LedgerEntry get(Serializable id)
    List<LedgerEntry> list(Map args)
    Number count()
    void delete(Serializable id)
    LedgerEntry save(LedgerEntry ledgerEntry)
    List<LedgerEntry> findAllByStatus(String status)
}
