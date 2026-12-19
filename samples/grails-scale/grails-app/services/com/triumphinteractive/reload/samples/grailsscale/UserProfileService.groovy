package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(UserProfile)
interface UserProfileService {
    UserProfile get(Serializable id)
    List<UserProfile> list(Map args)
    Number count()
    void delete(Serializable id)
    UserProfile save(UserProfile userProfile)
    List<UserProfile> findAllByStatus(String status)
}
