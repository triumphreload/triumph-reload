package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class QualityCheckController {

    QualityCheckService qualityCheckService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond qualityCheckService.list(params), model: [qualityCheckCount: qualityCheckService.count()]
    }

    def show(Long id) {
        respond qualityCheckService.get(id)
    }

    def create() {
        respond new QualityCheck(params)
    }

    def save(QualityCheck qualityCheck) {
        if (qualityCheck == null) {
            notFound()
            return
        }
        try {
            qualityCheckService.save(qualityCheck)
        } catch (ValidationException ignored) {
            respond qualityCheck.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'qualityCheck.label', default: 'QualityCheck'), qualityCheck.id]
                )
                redirect qualityCheck
            }
            '*' { respond qualityCheck, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond qualityCheckService.get(id)
    }

    def update(QualityCheck qualityCheck) {
        if (qualityCheck == null) {
            notFound()
            return
        }
        try {
            qualityCheckService.save(qualityCheck)
        } catch (ValidationException ignored) {
            respond qualityCheck.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'qualityCheck.label', default: 'QualityCheck'), qualityCheck.id]
                )
                redirect qualityCheck
            }
            '*' { respond qualityCheck, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        qualityCheckService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'qualityCheck.label', default: 'QualityCheck'), id]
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
                    args: [message(code: 'qualityCheck.label', default: 'QualityCheck'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
