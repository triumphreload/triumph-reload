<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'company.label', default: 'Company')}"/>
        <title><g:message code="default.show.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="show-company" class="content scaffold-show" role="main">
            <h1><g:message code="default.show.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:display bean="company"/>
            <g:form resource="${this.company}" method="DELETE">
                <fieldset class="buttons">
                    <g:link action="edit" id="${company?.id}">Edit</g:link>
                    <g:actionSubmit action="delete" value="${message(code: 'default.button.delete.label', default: 'Delete')}"
                                    onclick="return confirm('Are you sure?');"/>
                </fieldset>
            </g:form>
        </div>
    </body>
</html>
