<g:hiddenField name="id" value="${product?.id}"/>
<g:hiddenField name="version" value="${product?.version}"/>
    <f:all bean="product"/>
    <div class="fieldcontain">
        <label for="productCategory.id">ProductCategory</label>
        <g:select id="productCategory" name="productCategory.id" from="${ProductCategory.list()}"
                  optionKey="id" optionValue="name" required=""
                  value="${product?.productCategory?.id}"/>
    </div>
