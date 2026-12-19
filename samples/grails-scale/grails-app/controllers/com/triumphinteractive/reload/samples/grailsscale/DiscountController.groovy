package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class DiscountController {

    DiscountService discountService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond discountService.list(params), model: [discountCount: discountService.count()]
    }

    def show(Long id) {
        respond discountService.get(id)
    }

    def create() {
        respond new Discount(params)
    }

    def save(Discount discount) {
        if (discount == null) {
            notFound()
            return
        }
        try {
            discountService.save(discount)
        } catch (ValidationException ignored) {
            respond discount.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'discount.label', default: 'Discount'), discount.id]
                )
                redirect discount
            }
            '*' { respond discount, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond discountService.get(id)
    }

    def update(Discount discount) {
        if (discount == null) {
            notFound()
            return
        }
        try {
            discountService.save(discount)
        } catch (ValidationException ignored) {
            respond discount.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'discount.label', default: 'Discount'), discount.id]
                )
                redirect discount
            }
            '*' { respond discount, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        discountService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'discount.label', default: 'Discount'), id]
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
                    args: [message(code: 'discount.label', default: 'Discount'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
