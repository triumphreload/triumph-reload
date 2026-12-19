<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'qualityCheck.label', default: 'QualityCheck')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-qualityCheck" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${qualityCheckList}"/>
            <div class="pagination">
                <g:paginate total="${qualityCheckCount ?: 0}"/>
            </div>
            <g:link action="create">Create QualityCheck</g:link>
        </div>
    </body>
</html>
