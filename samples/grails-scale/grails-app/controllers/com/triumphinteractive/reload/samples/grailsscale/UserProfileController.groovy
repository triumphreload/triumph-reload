package com.triumphinteractive.reload.samples.grailsscale

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class UserProfileController {

    UserProfileService userProfileService

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']

    def index(Integer max) {
        params.max = Math.min(max ?: 10, 100)
        respond userProfileService.list(params), model: [userProfileCount: userProfileService.count()]
    }

    def show(Long id) {
        respond userProfileService.get(id)
    }

    def create() {
        respond new UserProfile(params)
    }

    def save(UserProfile userProfile) {
        if (userProfile == null) {
            notFound()
            return
        }
        try {
            userProfileService.save(userProfile)
        } catch (ValidationException ignored) {
            respond userProfile.errors, view: 'create'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: 'userProfile.label', default: 'UserProfile'), userProfile.id]
                )
                redirect userProfile
            }
            '*' { respond userProfile, [status: CREATED] }
        }
    }

    def edit(Long id) {
        respond userProfileService.get(id)
    }

    def update(UserProfile userProfile) {
        if (userProfile == null) {
            notFound()
            return
        }
        try {
            userProfileService.save(userProfile)
        } catch (ValidationException ignored) {
            respond userProfile.errors, view: 'edit'
            return
        }
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: 'userProfile.label', default: 'UserProfile'), userProfile.id]
                )
                redirect userProfile
            }
            '*' { respond userProfile, [status: OK] }
        }
    }

    def delete(Long id) {
        if (id == null) {
            notFound()
            return
        }
        userProfileService.delete(id)
        request.withFormat {
            form multipartForm {
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: 'userProfile.label', default: 'UserProfile'), id]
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
                    args: [message(code: 'userProfile.label', default: 'UserProfile'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }
            '*' { render status: NOT_FOUND }
        }
    }
}
