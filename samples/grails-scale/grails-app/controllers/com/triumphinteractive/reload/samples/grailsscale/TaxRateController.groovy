package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class TaxRateController {

    TaxRateService taxRateService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond taxRateService.list(params), model: [taxRateCount: taxRateService.count()]
    }

    def show(Long id) {
        respond taxRateService.get(id)
    }

    def create() {
        respond new TaxRate(params)
    }

    def save(TaxRate taxRate) {
        if (taxRate == null) {
            notFound()
            return
        }
        try {
            taxRateService.save(taxRate)
        } catch (ValidationException ignored) {
            respond taxRate.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'taxRate.label', default: 'TaxRate'), taxRate.id]
                )
                redirect taxRate
            }
            '*' { respond taxRate, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond taxRateService.get(id)
    }

    def update(TaxRate taxRate) {
        if (taxRate == null) {
            notFound()
            return
        }
        try {
            taxRateService.save(taxRate)
        } catch (ValidationException ignored) {
            respond taxRate.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'taxRate.label', default: 'TaxRate'), taxRate.id]
                )
                redirect taxRate
            }
            '*' { respond taxRate, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        taxRateService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'taxRate.label', default: 'TaxRate'), id]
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
                    args: [message(code: 'taxRate.label', default: 'TaxRate'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
