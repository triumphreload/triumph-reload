<g:hiddenField name="id" value="${employee?.id}"/>
<g:hiddenField name="version" value="${employee?.version}"/>
    <f:all bean="employee"/>
    <div class="fieldcontain">
        <label for="department.id">Department</label>
        <g:select id="department" name="department.id" from="${Department.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${employee?.department?.id}"/>
    </div>
