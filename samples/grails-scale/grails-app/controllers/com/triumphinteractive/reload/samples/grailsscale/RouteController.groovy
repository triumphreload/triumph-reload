package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class RouteController {

    RouteService routeService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond routeService.list(params), model: [routeCount: routeService.count()]
    }

    def show(Long id) {
        respond routeService.get(id)
    }

    def create() {
        respond new Route(params)
    }

    def save(Route route) {
        if (route == null) {
            notFound()
            return
        }
        try {
            routeService.save(route)
        } catch (ValidationException ignored) {
            respond route.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'route.label', default: 'Route'), route.id]
                )
                redirect route
            }
            '*' { respond route, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond routeService.get(id)
    }

    def update(Route route) {
        if (route == null) {
            notFound()
            return
        }
        try {
            routeService.save(route)
        } catch (ValidationException ignored) {
            respond route.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'route.label', default: 'Route'), route.id]
                )
                redirect route
            }
            '*' { respond route, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        routeService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'route.label', default: 'Route'), id]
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
                    args: [message(code: 'route.label', default: 'Route'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
