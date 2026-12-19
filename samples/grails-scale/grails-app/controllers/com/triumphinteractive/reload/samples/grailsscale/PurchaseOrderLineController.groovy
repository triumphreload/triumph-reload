package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class PurchaseOrderLineController {

    PurchaseOrderLineService purchaseOrderLineService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond purchaseOrderLineService.list(params), model: [purchaseOrderLineCount: purchaseOrderLineService.count()]
    }

    def show(Long id) {
        respond purchaseOrderLineService.get(id)
    }

    def create() {
        respond new PurchaseOrderLine(params)
    }

    def save(PurchaseOrderLine purchaseOrderLine) {
        if (purchaseOrderLine == null) {
            notFound()
            return
        }
        try {
            purchaseOrderLineService.save(purchaseOrderLine)
        } catch (ValidationException ignored) {
            respond purchaseOrderLine.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'purchaseOrderLine.label', default: 'PurchaseOrderLine'), purchaseOrderLine.id]
                )
                redirect purchaseOrderLine
            }
            '*' { respond purchaseOrderLine, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond purchaseOrderLineService.get(id)
    }

    def update(PurchaseOrderLine purchaseOrderLine) {
        if (purchaseOrderLine == null) {
            notFound()
            return
        }
        try {
            purchaseOrderLineService.save(purchaseOrderLine)
        } catch (ValidationException ignored) {
            respond purchaseOrderLine.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'purchaseOrderLine.label', default: 'PurchaseOrderLine'), purchaseOrderLine.id]
                )
                redirect purchaseOrderLine
            }
            '*' { respond purchaseOrderLine, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        purchaseOrderLineService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'purchaseOrderLine.label', default: 'PurchaseOrderLine'), id]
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
                    args: [message(code: 'purchaseOrderLine.label', default: 'PurchaseOrderLine'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
