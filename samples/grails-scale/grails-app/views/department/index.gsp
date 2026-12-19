<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'department.label', default: 'Department')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-department" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${departmentList}"/>
            <div class="pagination">
                <g:paginate total="${departmentCount ?: 0}"/>
            </div>
            <g:link action="create">Create Department</g:link>
        </div>
    </body>
</html>
