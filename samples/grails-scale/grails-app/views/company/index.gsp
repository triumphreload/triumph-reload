<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${message(code: 'company.label', default: 'Company')}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-company" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${flash.message}">
                <div class="message" role="status">${flash.message}</div>
            </g:if>
            <f:table collection="${companyList}"/>
            <div class="pagination">
                <g:paginate total="${companyCount ?: 0}"/>
            </div>
            <g:link action="create">Create Company</g:link>
        </div>
    </body>
</html>
