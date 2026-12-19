package com.triumphinteractive.reload.samples.grailsscale

import grails.gorm.services.Service

@Service(TaskItem)
interface TaskItemService {
    TaskItem get(Serializable id)
    List<TaskItem> list(Map args)
    Number count()
    void delete(Serializable id)
    TaskItem save(TaskItem taskItem)
    List<TaskItem> findAllByStatus(String status)
}
