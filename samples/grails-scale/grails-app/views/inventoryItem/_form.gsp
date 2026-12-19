<g:hiddenField name="id" value="${inventoryItem?.id}"/>
<g:hiddenField name="version" value="${inventoryItem?.version}"/>
    <f:all bean="inventoryItem"/>
    <div class="fieldcontain">
        <label for="warehouse.id">Warehouse</label>
        <g:select id="warehouse" name="warehouse.id" from="${Warehouse.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${inventoryItem?.warehouse?.id}"/>
    </div>
