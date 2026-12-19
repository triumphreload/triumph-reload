package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class AuditEventController {

    AuditEventService auditEventService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond auditEventService.list(params), model: [auditEventCount: auditEventService.count()]
    }

    def show(Long id) {
        respond auditEventService.get(id)
    }

    def create() {
        respond new AuditEvent(params)
    }

    def save(AuditEvent auditEvent) {
        if (auditEvent == null) {
            notFound()
            return
        }
        try {
            auditEventService.save(auditEvent)
        } catch (ValidationException ignored) {
            respond auditEvent.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'auditEvent.label', default: 'AuditEvent'), auditEvent.id]
                )
                redirect auditEvent
            }
            '*' { respond auditEvent, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond auditEventService.get(id)
    }

    def update(AuditEvent auditEvent) {
        if (auditEvent == null) {
            notFound()
            return
        }
        try {
            auditEventService.save(auditEvent)
        } catch (ValidationException ignored) {
            respond auditEvent.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'auditEvent.label', default: 'AuditEvent'), auditEvent.id]
                )
                redirect auditEvent
            }
            '*' { respond auditEvent, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        auditEventService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'auditEvent.label', default: 'AuditEvent'), id]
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
                    args: [message(code: 'auditEvent.label', default: 'AuditEvent'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
