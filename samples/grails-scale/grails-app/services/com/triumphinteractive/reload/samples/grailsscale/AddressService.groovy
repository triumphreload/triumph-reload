package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Address)
interface AddressService {
    Address get(Serializable id)
    List<Address> list(Map args)
    Number count()
    void delete(Serializable id)
    Address save(Address address)
    List<Address> findAllByStatus(String status)
}
