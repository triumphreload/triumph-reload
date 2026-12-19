package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class InvoiceLineController {

    InvoiceLineService invoiceLineService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond invoiceLineService.list(params), model: [invoiceLineCount: invoiceLineService.count()]
    }

    def show(Long id) {
        respond invoiceLineService.get(id)
    }

    def create() {
        respond new InvoiceLine(params)
    }

    def save(InvoiceLine invoiceLine) {
        if (invoiceLine == null) {
            notFound()
            return
        }
        try {
            invoiceLineService.save(invoiceLine)
        } catch (ValidationException ignored) {
            respond invoiceLine.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'invoiceLine.label', default: 'InvoiceLine'), invoiceLine.id]
                )
                redirect invoiceLine
            }
            '*' { respond invoiceLine, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond invoiceLineService.get(id)
    }

    def update(InvoiceLine invoiceLine) {
        if (invoiceLine == null) {
            notFound()
            return
        }
        try {
            invoiceLineService.save(invoiceLine)
        } catch (ValidationException ignored) {
            respond invoiceLine.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'invoiceLine.label', default: 'InvoiceLine'), invoiceLine.id]
                )
                redirect invoiceLine
            }
            '*' { respond invoiceLine, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        invoiceLineService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'invoiceLine.label', default: 'InvoiceLine'), id]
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
                    args: [message(code: 'invoiceLine.label', default: 'InvoiceLine'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
