package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class MaintenanceLogController {

    MaintenanceLogService maintenanceLogService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond maintenanceLogService.list(params), model: [maintenanceLogCount: maintenanceLogService.count()]
    }

    def show(Long id) {
        respond maintenanceLogService.get(id)
    }

    def create() {
        respond new MaintenanceLog(params)
    }

    def save(MaintenanceLog maintenanceLog) {
        if (maintenanceLog == null) {
            notFound()
            return
        }
        try {
            maintenanceLogService.save(maintenanceLog)
        } catch (ValidationException ignored) {
            respond maintenanceLog.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'maintenanceLog.label', default: 'MaintenanceLog'), maintenanceLog.id]
                )
                redirect maintenanceLog
            }
            '*' { respond maintenanceLog, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond maintenanceLogService.get(id)
    }

    def update(MaintenanceLog maintenanceLog) {
        if (maintenanceLog == null) {
            notFound()
            return
        }
        try {
            maintenanceLogService.save(maintenanceLog)
        } catch (ValidationException ignored) {
            respond maintenanceLog.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'maintenanceLog.label', default: 'MaintenanceLog'), maintenanceLog.id]
                )
                redirect maintenanceLog
            }
            '*' { respond maintenanceLog, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        maintenanceLogService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'maintenanceLog.label', default: 'MaintenanceLog'), id]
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
                    args: [message(code: 'maintenanceLog.label', default: 'MaintenanceLog'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
