package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class InventoryItemController {

    InventoryItemService inventoryItemService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond inventoryItemService.list(params), model: [inventoryItemCount: inventoryItemService.count()]
    }

    def show(Long id) {
        respond inventoryItemService.get(id)
    }

    def create() {
        respond new InventoryItem(params)
    }

    def save(InventoryItem inventoryItem) {
        if (inventoryItem == null) {
            notFound()
            return
        }
        try {
            inventoryItemService.save(inventoryItem)
        } catch (ValidationException ignored) {
            respond inventoryItem.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'inventoryItem.label', default: 'InventoryItem'), inventoryItem.id]
                )
                redirect inventoryItem
            }
            '*' { respond inventoryItem, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond inventoryItemService.get(id)
    }

    def update(InventoryItem inventoryItem) {
        if (inventoryItem == null) {
            notFound()
            return
        }
        try {
            inventoryItemService.save(inventoryItem)
        } catch (ValidationException ignored) {
            respond inventoryItem.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'inventoryItem.label', default: 'InventoryItem'), inventoryItem.id]
                )
                redirect inventoryItem
            }
            '*' { respond inventoryItem, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        inventoryItemService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'inventoryItem.label', default: 'InventoryItem'), id]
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
                    args: [message(code: 'inventoryItem.label', default: 'InventoryItem'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
