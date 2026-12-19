package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class ShipmentController {

    ShipmentService shipmentService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond shipmentService.list(params), model: [shipmentCount: shipmentService.count()]
    }

    def show(Long id) {
        respond shipmentService.get(id)
    }

    def create() {
        respond new Shipment(params)
    }

    def save(Shipment shipment) {
        if (shipment == null) {
            notFound()
            return
        }
        try {
            shipmentService.save(shipment)
        } catch (ValidationException ignored) {
            respond shipment.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'shipment.label', default: 'Shipment'), shipment.id]
                )
                redirect shipment
            }
            '*' { respond shipment, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond shipmentService.get(id)
    }

    def update(Shipment shipment) {
        if (shipment == null) {
            notFound()
            return
        }
        try {
            shipmentService.save(shipment)
        } catch (ValidationException ignored) {
            respond shipment.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'shipment.label', default: 'Shipment'), shipment.id]
                )
                redirect shipment
            }
            '*' { respond shipment, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        shipmentService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'shipment.label', default: 'Shipment'), id]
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
                    args: [message(code: 'shipment.label', default: 'Shipment'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
