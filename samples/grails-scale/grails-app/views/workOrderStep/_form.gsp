<g:hiddenField name="id" value="${workOrderStep?.id}"/>
<g:hiddenField name="version" value="${workOrderStep?.version}"/>
    <f:all bean="workOrderStep"/>
    <div class="fieldcontain">
        <label for="workOrder.id">WorkOrder</label>
        <g:select id="workOrder" name="workOrder.id" from="${WorkOrder.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${workOrderStep?.workOrder?.id}"/>
    </div>
