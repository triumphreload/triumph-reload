<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'warehouse.label', default: 'Warehouse')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-warehouse" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${warehouseList}"/>
            <div class="pagination">
                <g:paginate total="${warehouseCount ?: 0}"/>
            </div>
            <g:link action="create">Create Warehouse</g:link>
        </div>
    </body>
</html>
