package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class LedgerEntryController {

    LedgerEntryService ledgerEntryService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond ledgerEntryService.list(params), model: [ledgerEntryCount: ledgerEntryService.count()]
    }

    def show(Long id) {
        respond ledgerEntryService.get(id)
    }

    def create() {
        respond new LedgerEntry(params)
    }

    def save(LedgerEntry ledgerEntry) {
        if (ledgerEntry == null) {
            notFound()
            return
        }
        try {
            ledgerEntryService.save(ledgerEntry)
        } catch (ValidationException ignored) {
            respond ledgerEntry.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'ledgerEntry.label', default: 'LedgerEntry'), ledgerEntry.id]
                )
                redirect ledgerEntry
            }
            '*' { respond ledgerEntry, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond ledgerEntryService.get(id)
    }

    def update(LedgerEntry ledgerEntry) {
        if (ledgerEntry == null) {
            notFound()
            return
        }
        try {
            ledgerEntryService.save(ledgerEntry)
        } catch (ValidationException ignored) {
            respond ledgerEntry.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'ledgerEntry.label', default: 'LedgerEntry'), ledgerEntry.id]
                )
                redirect ledgerEntry
            }
            '*' { respond ledgerEntry, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        ledgerEntryService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'ledgerEntry.label', default: 'LedgerEntry'), id]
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
                    args: [message(code: 'ledgerEntry.label', default: 'LedgerEntry'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
