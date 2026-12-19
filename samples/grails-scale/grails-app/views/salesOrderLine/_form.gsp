<g:hiddenField name="id" value="${salesOrderLine?.id}"/>
<g:hiddenField name="version" value="${salesOrderLine?.version}"/>
    <f:all bean="salesOrderLine"/>
    <div class="fieldcontain">
        <label for="salesOrder.id">SalesOrder</label>
        <g:select id="salesOrder" name="salesOrder.id" from="${SalesOrder.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${salesOrderLine?.salesOrder?.id}"/>
    </div>
