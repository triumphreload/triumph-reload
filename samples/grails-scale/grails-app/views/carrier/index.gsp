<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'carrier.label', default: 'Carrier')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-carrier" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${carrierList}"/>
            <div class="pagination">
                <g:paginate total="${carrierCount ?: 0}"/>
            </div>
            <g:link action="create">Create Carrier</g:link>
        </div>
    </body>
</html>
