<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'purchaseOrderLine.label', default: 'PurchaseOrderLine')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-purchaseOrderLine" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${purchaseOrderLineList}"/>
            <div class="pagination">
                <g:paginate total="${purchaseOrderLineCount ?: 0}"/>
            </div>
            <g:link action="create">Create PurchaseOrderLine</g:link>
        </div>
    </body>
</html>
