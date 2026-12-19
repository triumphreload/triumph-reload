package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Account)
interface AccountService {
    Account get(Serializable id)
    List<Account> list(Map args)
    Number count()
    void delete(Serializable id)
    Account save(Account account)
    List<Account> findAllByStatus(String status)
}
