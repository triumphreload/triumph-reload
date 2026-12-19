package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class PriceListItemController {

    PriceListItemService priceListItemService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond priceListItemService.list(params), model: [priceListItemCount: priceListItemService.count()]
    }

    def show(Long id) {
        respond priceListItemService.get(id)
    }

    def create() {
        respond new PriceListItem(params)
    }

    def save(PriceListItem priceListItem) {
        if (priceListItem == null) {
            notFound()
            return
        }
        try {
            priceListItemService.save(priceListItem)
        } catch (ValidationException ignored) {
            respond priceListItem.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'priceListItem.label', default: 'PriceListItem'), priceListItem.id]
                )
                redirect priceListItem
            }
            '*' { respond priceListItem, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond priceListItemService.get(id)
    }

    def update(PriceListItem priceListItem) {
        if (priceListItem == null) {
            notFound()
            return
        }
        try {
            priceListItemService.save(priceListItem)
        } catch (ValidationException ignored) {
            respond priceListItem.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'priceListItem.label', default: 'PriceListItem'), priceListItem.id]
                )
                redirect priceListItem
            }
            '*' { respond priceListItem, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        priceListItemService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'priceListItem.label', default: 'PriceListItem'), id]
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
                    args: [message(code: 'priceListItem.label', default: 'PriceListItem'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
