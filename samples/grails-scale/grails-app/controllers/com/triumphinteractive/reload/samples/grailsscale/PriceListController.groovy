package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class PriceListController {

    PriceListService priceListService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond priceListService.list(params), model: [priceListCount: priceListService.count()]
    }

    def show(Long id) {
        respond priceListService.get(id)
    }

    def create() {
        respond new PriceList(params)
    }

    def save(PriceList priceList) {
        if (priceList == null) {
            notFound()
            return
        }
        try {
            priceListService.save(priceList)
        } catch (ValidationException ignored) {
            respond priceList.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'priceList.label', default: 'PriceList'), priceList.id]
                )
                redirect priceList
            }
            '*' { respond priceList, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond priceListService.get(id)
    }

    def update(PriceList priceList) {
        if (priceList == null) {
            notFound()
            return
        }
        try {
            priceListService.save(priceList)
        } catch (ValidationException ignored) {
            respond priceList.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'priceList.label', default: 'PriceList'), priceList.id]
                )
                redirect priceList
            }
            '*' { respond priceList, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        priceListService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'priceList.label', default: 'PriceList'), id]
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
                    args: [message(code: 'priceList.label', default: 'PriceList'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
