package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class WorkOrderController {

    WorkOrderService workOrderService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond workOrderService.list(params), model: [workOrderCount: workOrderService.count()]
    }

    def show(Long id) {
        respond workOrderService.get(id)
    }

    def create() {
        respond new WorkOrder(params)
    }

    def save(WorkOrder workOrder) {
        if (workOrder == null) {
            notFound()
            return
        }
        try {
            workOrderService.save(workOrder)
        } catch (ValidationException ignored) {
            respond workOrder.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'workOrder.label', default: 'WorkOrder'), workOrder.id]
                )
                redirect workOrder
            }
            '*' { respond workOrder, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond workOrderService.get(id)
    }

    def update(WorkOrder workOrder) {
        if (workOrder == null) {
            notFound()
            return
        }
        try {
            workOrderService.save(workOrder)
        } catch (ValidationException ignored) {
            respond workOrder.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'workOrder.label', default: 'WorkOrder'), workOrder.id]
                )
                redirect workOrder
            }
            '*' { respond workOrder, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        workOrderService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'workOrder.label', default: 'WorkOrder'), id]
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
                    args: [message(code: 'workOrder.label', default: 'WorkOrder'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
