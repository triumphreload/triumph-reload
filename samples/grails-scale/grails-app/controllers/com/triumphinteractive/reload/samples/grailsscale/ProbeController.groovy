package com.triumphinteractive.reload.samples.grailsscale

import groovy.json.JsonOutput

class ProbeController {

    CustomerService customerService

    static allowedMethods = [
        index: 'GET',
        domain: 'GET',
        domainPersistence: 'GET',
        gsp: 'GET',
        taglib: 'GET',
        i18n: 'GET',
        page: 'GET',
        template: 'GET',
        config: 'GET',
        command: 'GET'
    ]

    def index() {
        def hasFinder = customerService.class.methods*.name.contains('findByName')
        def finderResult = 'absent'
        def finderTransaction = new java.util.concurrent.atomic.AtomicBoolean(false)
        if (hasFinder) {
            def context = grailsApplication.mainContext
            def listener = { event ->
                if (event instanceof org.grails.datastore.mapping.query.event.PreQueryEvent) {
                    finderTransaction.set(org.springframework.transaction.support.TransactionSynchronizationManager
                        .isActualTransactionActive())
                }
            } as org.springframework.context.ApplicationListener
            context.addApplicationListener(listener)
            try {
                finderResult = customerService.findByName('Customer 1')?.name
                assert customerService.findByName('not-a-customer') == null
            } finally {
                context.removeApplicationListener(listener)
            }
        }
        render text: JsonOutput.toJson([
            pid: ProcessHandle.current().pid(),
            probeControllerIdentity: System.identityHashCode(this),
            customerServiceIdentity: System.identityHashCode(customerService),
            interceptor: request.getAttribute('evidence'),
            message: customerService.evidence(),
            controllerMessage: CustomerController.evidence(),
            customerCount: customerService.count(),
            serviceHasFindByName: hasFinder,
            finderResult: finderResult,
            finderTransaction: finderTransaction.get(),
            bootstrap: System.getProperty('scale.bootstrap', 'missing')
        ]), contentType: 'application/json'
    }

    def domain() {
        try {
            def entity = Customer.gormPersistentEntity
            def names = entity.persistentProperties.collect { it.name }.sort().join(',')
            def statusProperty = Customer.constrainedProperties?.get('status')
            def inList = statusProperty?.inList
            def statusValues = inList == null ? 'none' : inList.collect { it.toString() }.join('|')
            def assocNames = entity.associations*.name.sort()
            def assoc = assocNames ? assocNames.join(',') : 'none'
            render text: names + '|status=' + statusValues + '|assoc=' + assoc, contentType: 'text/plain'
        } catch (Exception exception) {
            render text: 'domain-error:' + exception.class.simpleName + ':' + exception.message, contentType: 'text/plain'
        }
    }

    def domainPersistence() {
        def entity = Customer.gormPersistentEntity
        boolean scalar = entity.getPropertyByName('reloadMarker') != null
        boolean collection = entity.associations*.name.contains('labels')
        def statuses = Customer.constrainedProperties?.get('status')?.inList
        assert statuses == ['ACTIVE', 'INACTIVE'] || statuses == ['ACTIVE', 'INACTIVE', 'ARCHIVED']
        boolean constraint = statuses.contains('ARCHIVED')
        assert [scalar, collection, constraint].count(true) <= 1
        if (!scalar && !collection && !constraint) {
            render text: 'baseline', contentType: 'text/plain'
            return
        }
        Customer.withTransaction { transaction ->
            def customer = new Customer(name: 'scope-proof', status: constraint ? 'ARCHIVED' : 'ACTIVE')
            if (scalar) {
                customer.properties = [reloadMarker: 'bound-marker']
                assert customer.reloadMarker == 'bound-marker'
            }
            if (collection) {
                customer.addToLabels('scope-label')
            }
            customer.save(flush: true, failOnError: true)
            def id = customer.id
            Customer.withSession { it.clear() }
            def loaded = Customer.get(id)
            if (scalar) {
                assert loaded.reloadMarker == 'bound-marker'
                assert loaded.isAttached() && !loaded.isDirty('reloadMarker')
                loaded.reloadMarker = 'updated-marker'
                assert loaded.isDirty('reloadMarker')
                assert loaded.getPersistentValue('reloadMarker') == 'bound-marker'
            }
            if (collection) {
                assert (loaded.labels as Set) == (['scope-label'] as Set)
                loaded.removeFromLabels('scope-label')
            }
            if (constraint) {
                assert loaded.status == 'ARCHIVED'
                assert !new Customer(name: 'invalid', status: 'UNKNOWN').validate()
            }
            loaded.save(flush: true, failOnError: true)
            Customer.withSession { it.clear() }
            if (scalar) {
                assert Customer.get(id).reloadMarker == 'updated-marker'
                assert Customer.findByReloadMarker('updated-marker')?.id == id
                assert Customer.findByReloadMarker('bound-marker') == null
            }
            if (collection) {
                assert Customer.get(id).labels.isEmpty()
            }
            transaction.setRollbackOnly()
        }
        render text: (scalar ? 'property-verified' : collection ? 'collection-verified' : 'constraint-verified'),
            contentType: 'text/plain'
    }

    def page() {
        render view: 'page'
    }

    def template() {
        render view: 'composed'
    }

    def config() {
        render text: grailsApplication.config.getProperty('triumph.probe', String, 'missing'), contentType: 'text/plain'
    }

    def command() {
        try {
            def cmd = new NameCommand(name: '123456789')
            render text: cmd.validate() ? 'outcome=accepted' : 'outcome=rejected', contentType: 'text/plain'
        } catch (Exception exception) {
            render text: 'command-error:' + exception.class.simpleName + ':' + exception.message, contentType: 'text/plain'
        }
    }

    def gsp() {
        render view: 'status'
    }

    def taglib() {
        render view: 'taglib'
    }

    def i18n() {
        render text: message(code: 'sample.greeting'), contentType: 'text/plain'
    }

}
