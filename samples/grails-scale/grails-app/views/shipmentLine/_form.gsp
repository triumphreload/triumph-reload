<g:hiddenField name="id" value="${shipmentLine?.id}"/>
<g:hiddenField name="version" value="${shipmentLine?.version}"/>
    <f:all bean="shipmentLine"/>
    <div class="fieldcontain">
        <label for="shipment.id">Shipment</label>
        <g:select id="shipment" name="shipment.id" from="${Shipment.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${shipmentLine?.shipment?.id}"/>
    </div>
