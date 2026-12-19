package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(Product)
interface ProductService {
    Product get(Serializable id)
    List<Product> list(Map args)
    Number count()
    void delete(Serializable id)
    Product save(Product product)
    List<Product> findAllByStatus(String status)
}
