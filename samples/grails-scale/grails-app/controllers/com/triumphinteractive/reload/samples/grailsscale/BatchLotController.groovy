package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class BatchLotController {

    BatchLotService batchLotService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond batchLotService.list(params), model: [batchLotCount: batchLotService.count()]
    }

    def show(Long id) {
        respond batchLotService.get(id)
    }

    def create() {
        respond new BatchLot(params)
    }

    def save(BatchLot batchLot) {
        if (batchLot == null) {
            notFound()
            return
        }
        try {
            batchLotService.save(batchLot)
        } catch (ValidationException ignored) {
            respond batchLot.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'batchLot.label', default: 'BatchLot'), batchLot.id]
                )
                redirect batchLot
            }
            '*' { respond batchLot, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond batchLotService.get(id)
    }

    def update(BatchLot batchLot) {
        if (batchLot == null) {
            notFound()
            return
        }
        try {
            batchLotService.save(batchLot)
        } catch (ValidationException ignored) {
            respond batchLot.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'batchLot.label', default: 'BatchLot'), batchLot.id]
                )
                redirect batchLot
            }
            '*' { respond batchLot, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        batchLotService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'batchLot.label', default: 'BatchLot'), id]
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
                    args: [message(code: 'batchLot.label', default: 'BatchLot'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
