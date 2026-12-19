<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'batchLot.label', default: 'BatchLot')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-batchLot" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${batchLotList}"/>
            <div class="pagination">
                <g:paginate total="${batchLotCount ?: 0}"/>
            </div>
            <g:link action="create">Create BatchLot</g:link>
        </div>
    </body>
</html>
