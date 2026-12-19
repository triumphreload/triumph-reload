package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class CustomerController {

    CustomerService customerService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    static String evidence() {
        'controller-v1'
    }

    static String unusedReloadHelper() {
        'helper-v1'
    }

    def evidenceAction() {
        render text: 'controller-v1', contentType: 'text/plain'
    }

    private String signatureEvidence() {
        'controller-v1'
    }

    def signatureAction() {
        render text: signatureEvidence(), contentType: 'text/plain'
    }

    def fieldAction() {
        render text: 'controller-v1', contentType: 'text/plain'
    }

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond customerService.list(params), model: [customerCount: customerService.count()]
    }

    def show(Long id) {
        respond customerService.get(id)
    }

    def create() {
        respond new Customer(params)
    }

    def save(Customer customer) {
        if (customer == null) {
            notFound()
            return
        }
        try {
            customerService.save(customer)
        } catch (ValidationException ignored) {
            respond customer.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'customer.label', default: 'Customer'), customer.id]
                )
                redirect customer
            }
            '*' { respond customer, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond customerService.get(id)
    }

    def update(Customer customer) {
        if (customer == null) {
            notFound()
            return
        }
        try {
            customerService.save(customer)
        } catch (ValidationException ignored) {
            respond customer.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'customer.label', default: 'Customer'), customer.id]
                )
                redirect customer
            }
            '*' { respond customer, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        customerService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'customer.label', default: 'Customer'), id]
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
                    args: [message(code: 'customer.label', default: 'Customer'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
