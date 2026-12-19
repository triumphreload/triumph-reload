package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Asset)
interface AssetService {
    Asset get(Serializable id)
    List<Asset> list(Map args)
    Number count()
    void delete(Serializable id)
    Asset save(Asset asset)
    List<Asset> findAllByStatus(String status)
}
