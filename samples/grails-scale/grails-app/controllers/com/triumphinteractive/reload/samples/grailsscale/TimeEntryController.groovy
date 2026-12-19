package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class TimeEntryController {

    TimeEntryService timeEntryService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond timeEntryService.list(params), model: [timeEntryCount: timeEntryService.count()]
    }

    def show(Long id) {
        respond timeEntryService.get(id)
    }

    def create() {
        respond new TimeEntry(params)
    }

    def save(TimeEntry timeEntry) {
        if (timeEntry == null) {
            notFound()
            return
        }
        try {
            timeEntryService.save(timeEntry)
        } catch (ValidationException ignored) {
            respond timeEntry.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'timeEntry.label', default: 'TimeEntry'), timeEntry.id]
                )
                redirect timeEntry
            }
            '*' { respond timeEntry, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond timeEntryService.get(id)
    }

    def update(TimeEntry timeEntry) {
        if (timeEntry == null) {
            notFound()
            return
        }
        try {
            timeEntryService.save(timeEntry)
        } catch (ValidationException ignored) {
            respond timeEntry.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'timeEntry.label', default: 'TimeEntry'), timeEntry.id]
                )
                redirect timeEntry
            }
            '*' { respond timeEntry, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        timeEntryService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'timeEntry.label', default: 'TimeEntry'), id]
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
                    args: [message(code: 'timeEntry.label', default: 'TimeEntry'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
