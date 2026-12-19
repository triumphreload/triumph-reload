package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class ReportJobController {

    ReportJobService reportJobService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond reportJobService.list(params), model: [reportJobCount: reportJobService.count()]
    }

    def show(Long id) {
        respond reportJobService.get(id)
    }

    def create() {
        respond new ReportJob(params)
    }

    def save(ReportJob reportJob) {
        if (reportJob == null) {
            notFound()
            return
        }
        try {
            reportJobService.save(reportJob)
        } catch (ValidationException ignored) {
            respond reportJob.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'reportJob.label', default: 'ReportJob'), reportJob.id]
                )
                redirect reportJob
            }
            '*' { respond reportJob, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond reportJobService.get(id)
    }

    def update(ReportJob reportJob) {
        if (reportJob == null) {
            notFound()
            return
        }
        try {
            reportJobService.save(reportJob)
        } catch (ValidationException ignored) {
            respond reportJob.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'reportJob.label', default: 'ReportJob'), reportJob.id]
                )
                redirect reportJob
            }
            '*' { respond reportJob, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        reportJobService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'reportJob.label', default: 'ReportJob'), id]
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
                    args: [message(code: 'reportJob.label', default: 'ReportJob'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
