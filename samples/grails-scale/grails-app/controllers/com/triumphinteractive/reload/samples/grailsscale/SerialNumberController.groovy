package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class SerialNumberController {

    SerialNumberService serialNumberService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond serialNumberService.list(params), model: [serialNumberCount: serialNumberService.count()]
    }

    def show(Long id) {
        respond serialNumberService.get(id)
    }

    def create() {
        respond new SerialNumber(params)
    }

    def save(SerialNumber serialNumber) {
        if (serialNumber == null) {
            notFound()
            return
        }
        try {
            serialNumberService.save(serialNumber)
        } catch (ValidationException ignored) {
            respond serialNumber.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'serialNumber.label', default: 'SerialNumber'), serialNumber.id]
                )
                redirect serialNumber
            }
            '*' { respond serialNumber, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond serialNumberService.get(id)
    }

    def update(SerialNumber serialNumber) {
        if (serialNumber == null) {
            notFound()
            return
        }
        try {
            serialNumberService.save(serialNumber)
        } catch (ValidationException ignored) {
            respond serialNumber.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'serialNumber.label', default: 'SerialNumber'), serialNumber.id]
                )
                redirect serialNumber
            }
            '*' { respond serialNumber, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        serialNumberService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'serialNumber.label', default: 'SerialNumber'), id]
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
                    args: [message(code: 'serialNumber.label', default: 'SerialNumber'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
