package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(ProductCategory)
interface ProductCategoryService {
    ProductCategory get(Serializable id)
    List<ProductCategory> list(Map args)
    Number count()
    void delete(Serializable id)
    ProductCategory save(ProductCategory productCategory)
    List<ProductCategory> findAllByStatus(String status)
}
