package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class ShipmentLineController {

    ShipmentLineService shipmentLineService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond shipmentLineService.list(params), model: [shipmentLineCount: shipmentLineService.count()]
    }

    def show(Long id) {
        respond shipmentLineService.get(id)
    }

    def create() {
        respond new ShipmentLine(params)
    }

    def save(ShipmentLine shipmentLine) {
        if (shipmentLine == null) {
            notFound()
            return
        }
        try {
            shipmentLineService.save(shipmentLine)
        } catch (ValidationException ignored) {
            respond shipmentLine.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'shipmentLine.label', default: 'ShipmentLine'), shipmentLine.id]
                )
                redirect shipmentLine
            }
            '*' { respond shipmentLine, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond shipmentLineService.get(id)
    }

    def update(ShipmentLine shipmentLine) {
        if (shipmentLine == null) {
            notFound()
            return
        }
        try {
            shipmentLineService.save(shipmentLine)
        } catch (ValidationException ignored) {
            respond shipmentLine.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'shipmentLine.label', default: 'ShipmentLine'), shipmentLine.id]
                )
                redirect shipmentLine
            }
            '*' { respond shipmentLine, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        shipmentLineService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'shipmentLine.label', default: 'ShipmentLine'), id]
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
                    args: [message(code: 'shipmentLine.label', default: 'ShipmentLine'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
