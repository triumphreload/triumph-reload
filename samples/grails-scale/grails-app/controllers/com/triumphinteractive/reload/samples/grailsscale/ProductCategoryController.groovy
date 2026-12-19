package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class ProductCategoryController {

    ProductCategoryService productCategoryService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond productCategoryService.list(params), model: [productCategoryCount: productCategoryService.count()]
    }

    def show(Long id) {
        respond productCategoryService.get(id)
    }

    def create() {
        respond new ProductCategory(params)
    }

    def save(ProductCategory productCategory) {
        if (productCategory == null) {
            notFound()
            return
        }
        try {
            productCategoryService.save(productCategory)
        } catch (ValidationException ignored) {
            respond productCategory.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'productCategory.label', default: 'ProductCategory'), productCategory.id]
                )
                redirect productCategory
            }
            '*' { respond productCategory, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond productCategoryService.get(id)
    }

    def update(ProductCategory productCategory) {
        if (productCategory == null) {
            notFound()
            return
        }
        try {
            productCategoryService.save(productCategory)
        } catch (ValidationException ignored) {
            respond productCategory.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'productCategory.label', default: 'ProductCategory'), productCategory.id]
                )
                redirect productCategory
            }
            '*' { respond productCategory, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        productCategoryService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'productCategory.label', default: 'ProductCategory'), id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NO_CONTENT }
        }
    }

    protected void notFound() {
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.not.found.message',
                    args: [message(code: 'productCategory.label', default: 'ProductCategory'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
