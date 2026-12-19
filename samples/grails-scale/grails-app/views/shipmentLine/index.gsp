<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'shipmentLine.label', default: 'ShipmentLine')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-shipmentLine" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${shipmentLineList}"/>
            <div class="pagination">
                <g:paginate total="${shipmentLineCount ?: 0}"/>
            </div>
            <g:link action="create">Create ShipmentLine</g:link>
        </div>
    </body>
</html>
