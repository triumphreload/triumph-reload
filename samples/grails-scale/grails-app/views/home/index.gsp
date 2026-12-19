<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <title>Triumph Reload Grails Scale</title>
    </head>
    <body>
        <h1>Scale resources</h1>
        <table>
            <thead>
                <tr>
                    <th>Domain</th>
                    <th>Count</th>
                </tr>
            </thead>
            <tbody>
                <g:each in="${resources}" var="row">
                    <tr>
                        <td><g:link controller="${row.controller}">${row.name}</g:link></td>
                        <td>${row.count}</td>
                    </tr>
                </g:each>
            </tbody>
        </table>
    </body>
</html>
