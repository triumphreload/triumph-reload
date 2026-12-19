package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class SalesOrderController {

    SalesOrderService salesOrderService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond salesOrderService.list(params), model: [salesOrderCount: salesOrderService.count()]
    }

    def show(Long id) {
        respond salesOrderService.get(id)
    }

    def create() {
        respond new SalesOrder(params)
    }

    def save(SalesOrder salesOrder) {
        if (salesOrder == null) {
            notFound()
            return
        }
        try {
            salesOrderService.save(salesOrder)
        } catch (ValidationException ignored) {
            respond salesOrder.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'salesOrder.label', default: 'SalesOrder'), salesOrder.id]
                )
                redirect salesOrder
            }
            '*' { respond salesOrder, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond salesOrderService.get(id)
    }

    def update(SalesOrder salesOrder) {
        if (salesOrder == null) {
            notFound()
            return
        }
        try {
            salesOrderService.save(salesOrder)
        } catch (ValidationException ignored) {
            respond salesOrder.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'salesOrder.label', default: 'SalesOrder'), salesOrder.id]
                )
                redirect salesOrder
            }
            '*' { respond salesOrder, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        salesOrderService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'salesOrder.label', default: 'SalesOrder'), id]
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
                    args: [message(code: 'salesOrder.label', default: 'SalesOrder'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
