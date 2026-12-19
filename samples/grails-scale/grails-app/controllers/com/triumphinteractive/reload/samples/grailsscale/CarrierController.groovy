package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class CarrierController {

    CarrierService carrierService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond carrierService.list(params), model: [carrierCount: carrierService.count()]
    }

    def show(Long id) {
        respond carrierService.get(id)
    }

    def create() {
        respond new Carrier(params)
    }

    def save(Carrier carrier) {
        if (carrier == null) {
            notFound()
            return
        }
        try {
            carrierService.save(carrier)
        } catch (ValidationException ignored) {
            respond carrier.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'carrier.label', default: 'Carrier'), carrier.id]
                )
                redirect carrier
            }
            '*' { respond carrier, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond carrierService.get(id)
    }

    def update(Carrier carrier) {
        if (carrier == null) {
            notFound()
            return
        }
        try {
            carrierService.save(carrier)
        } catch (ValidationException ignored) {
            respond carrier.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'carrier.label', default: 'Carrier'), carrier.id]
                )
                redirect carrier
            }
            '*' { respond carrier, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        carrierService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'carrier.label', default: 'Carrier'), id]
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
                    args: [message(code: 'carrier.label', default: 'Carrier'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
