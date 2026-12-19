<g:hiddenField name="id" value="${priceListItem?.id}"/>
<g:hiddenField name="version" value="${priceListItem?.version}"/>
    <f:all bean="priceListItem"/>
    <div class="fieldcontain">
        <label for="priceList.id">PriceList</label>
        <g:select id="priceList" name="priceList.id" from="${PriceList.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${priceListItem?.priceList?.id}"/>
    </div>
