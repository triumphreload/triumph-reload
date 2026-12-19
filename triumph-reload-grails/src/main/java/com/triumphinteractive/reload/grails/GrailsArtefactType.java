package com.triumphinteractive.reload.grails;

/**
 * Grails artefact categories that have distinct reload safety boundaries.
 */
public enum GrailsArtefactType {
    /** A web controller. */
    CONTROLLER,
    /** A Spring-managed Grails service. */
    SERVICE,
    /** A GORM persistent entity. */
    DOMAIN,
    /** A GSP tag library. */
    TAGLIB,
    /** The URL mappings definition. */
    URL_MAPPINGS,
    /** A request interceptor. */
    INTERCEPTOR,
    /** A command object. */
    COMMAND,
    /** A GSP or other view template. */
    VIEW,
    /** A Grails BootStrap class under grails-app/init. */
    BOOTSTRAP,
    /** A source that is not a recognised Grails artefact. */
    OTHER
}
