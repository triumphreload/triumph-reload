package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Setting)
interface SettingService {
    Setting get(Serializable id)
    List<Setting> list(Map args)
    Number count()
    void delete(Serializable id)
    Setting save(Setting setting)
    List<Setting> findAllByStatus(String status)
}
