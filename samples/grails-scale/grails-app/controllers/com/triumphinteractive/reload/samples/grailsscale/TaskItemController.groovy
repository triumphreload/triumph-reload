package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class TaskItemController {

    TaskItemService taskItemService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond taskItemService.list(params), model: [taskItemCount: taskItemService.count()]
    }

    def show(Long id) {
        respond taskItemService.get(id)
    }

    def create() {
        respond new TaskItem(params)
    }

    def save(TaskItem taskItem) {
        if (taskItem == null) {
            notFound()
            return
        }
        try {
            taskItemService.save(taskItem)
        } catch (ValidationException ignored) {
            respond taskItem.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'taskItem.label', default: 'TaskItem'), taskItem.id]
                )
                redirect taskItem
            }
            '*' { respond taskItem, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond taskItemService.get(id)
    }

    def update(TaskItem taskItem) {
        if (taskItem == null) {
            notFound()
            return
        }
        try {
            taskItemService.save(taskItem)
        } catch (ValidationException ignored) {
            respond taskItem.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'taskItem.label', default: 'TaskItem'), taskItem.id]
                )
                redirect taskItem
            }
            '*' { respond taskItem, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        taskItemService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'taskItem.label', default: 'TaskItem'), id]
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
                    args: [message(code: 'taskItem.label', default: 'TaskItem'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
