<g:hiddenField name="id" value="${invoiceLine?.id}"/>
<g:hiddenField name="version" value="${invoiceLine?.version}"/>
    <f:all bean="invoiceLine"/>
    <div class="fieldcontain">
        <label for="invoice.id">Invoice</label>
        <g:select id="invoice" name="invoice.id" from="${Invoice.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${invoiceLine?.invoice?.id}"/>
    </div>
