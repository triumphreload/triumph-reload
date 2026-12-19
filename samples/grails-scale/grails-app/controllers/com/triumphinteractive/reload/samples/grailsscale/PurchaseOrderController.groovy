package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class PurchaseOrderController {

    PurchaseOrderService purchaseOrderService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond purchaseOrderService.list(params), model: [purchaseOrderCount: purchaseOrderService.count()]
    }

    def show(Long id) {
        respond purchaseOrderService.get(id)
    }

    def create() {
        respond new PurchaseOrder(params)
    }

    def save(PurchaseOrder purchaseOrder) {
        if (purchaseOrder == null) {
            notFound()
            return
        }
        try {
            purchaseOrderService.save(purchaseOrder)
        } catch (ValidationException ignored) {
            respond purchaseOrder.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'purchaseOrder.label', default: 'PurchaseOrder'), purchaseOrder.id]
                )
                redirect purchaseOrder
            }
            '*' { respond purchaseOrder, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond purchaseOrderService.get(id)
    }

    def update(PurchaseOrder purchaseOrder) {
        if (purchaseOrder == null) {
            notFound()
            return
        }
        try {
            purchaseOrderService.save(purchaseOrder)
        } catch (ValidationException ignored) {
            respond purchaseOrder.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'purchaseOrder.label', default: 'PurchaseOrder'), purchaseOrder.id]
                )
                redirect purchaseOrder
            }
            '*' { respond purchaseOrder, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        purchaseOrderService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'purchaseOrder.label', default: 'PurchaseOrder'), id]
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
                    args: [message(code: 'purchaseOrder.label', default: 'PurchaseOrder'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
