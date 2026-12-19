<g:hiddenField name="id" value="${purchaseOrderLine?.id}"/>
<g:hiddenField name="version" value="${purchaseOrderLine?.version}"/>
    <f:all bean="purchaseOrderLine"/>
    <div class="fieldcontain">
        <label for="purchaseOrder.id">PurchaseOrder</label>
        <g:select id="purchaseOrder" name="purchaseOrder.id" from="${PurchaseOrder.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${purchaseOrderLine?.purchaseOrder?.id}"/>
    </div>
