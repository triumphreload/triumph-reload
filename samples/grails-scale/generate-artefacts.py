#!/usr/bin/env python3
"""Generate committed Grails scale-fixture domains, services, controllers, and views."""

from __future__ import annotations

from pathlib import Path

ROOT = Path(__file__).resolve().parent
PKG = "com.triumphinteractive.reload.samples.grailsscale"
PKG_DIR = Path(*PKG.split("."))

# Exact fixture domain names. Company is appended so the committed set is 50;
# the named list in the original request had 49 unique titles.
DOMAINS: tuple[str, ...] = (
    "Customer",
    "Supplier",
    "Product",
    "ProductCategory",
    "Warehouse",
    "InventoryItem",
    "PurchaseOrder",
    "PurchaseOrderLine",
    "SalesOrder",
    "SalesOrderLine",
    "Invoice",
    "InvoiceLine",
    "Payment",
    "Shipment",
    "ShipmentLine",
    "Employee",
    "Department",
    "Address",
    "Contact",
    "Account",
    "LedgerEntry",
    "TaxRate",
    "Discount",
    "PriceList",
    "PriceListItem",
    "WorkOrder",
    "WorkOrderStep",
    "Machine",
    "MaintenanceLog",
    "QualityCheck",
    "BatchLot",
    "SerialNumber",
    "Carrier",
    "Route",
    "Location",
    "Asset",
    "Contract",
    "Project",
    "TaskItem",
    "TimeEntry",
    "NoteEntry",
    "Attachment",
    "AuditEvent",
    "Notification",
    "Role",
    "Permission",
    "UserProfile",
    "Setting",
    "ReportJob",
    "Company",
)

BELONGS_TO: dict[str, str] = {
    "PurchaseOrderLine": "PurchaseOrder",
    "SalesOrderLine": "SalesOrder",
    "InvoiceLine": "Invoice",
    "ShipmentLine": "Shipment",
    "PriceListItem": "PriceList",
    "WorkOrderStep": "WorkOrder",
    "Employee": "Department",
    "InventoryItem": "Warehouse",
    "Product": "ProductCategory",
}

USE_FIELDS = True


def decapitalize(name: str) -> str:
    if not name:
        return name
    if len(name) > 1 and name[0].isupper() and name[1].isupper():
        return name
    return name[0].lower() + name[1:]


def write_text(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if not content.endswith("\n"):
        content += "\n"
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        handle.write(content)


def domain_source(name: str) -> str:
    parent = BELONGS_TO.get(name)
    belongs = ""
    if parent:
        property_name = decapitalize(parent)
        belongs = f"\n    static belongsTo = [{property_name}: {parent}]\n"
    return f"""package {PKG}

class {name} {{
    String name
    String description
    String status
    Date dateCreated
    Date lastUpdated
{belongs}
    static constraints = {{
        name blank: false
        description nullable: true
        status inList: ['ACTIVE', 'INACTIVE']
    }}
}}
"""


def service_source(name: str) -> str:
    if name == "Customer":
        return f"""package {PKG}

import grails.gorm.services.Service

@Service(Customer)
abstract class CustomerService {{
    abstract Customer get(Serializable id)
    abstract List<Customer> list(Map args)
    abstract Number count()
    abstract void delete(Serializable id)
    abstract Customer save(Customer customer)
    abstract List<Customer> findAllByStatus(String status)

    String evidence() {{
        'scale-v1'
    }}
}}
"""
    return f"""package {PKG}

import grails.gorm.services.Service

@Service({name})
interface {name}Service {{
    {name} get(Serializable id)
    List<{name}> list(Map args)
    Number count()
    void delete(Serializable id)
    {name} save({name} {decapitalize(name)})
    List<{name}> findAllByStatus(String status)
}}
"""


def controller_source(name: str) -> str:
    prop = decapitalize(name)
    service = f"{prop}Service"
    evidence = ""
    if name == "Customer":
        evidence = """
    static String evidence() {
        'controller-v1'
    }

    static String unusedReloadHelper() {
        'helper-v1'
    }

    def evidenceAction() {
        render text: 'controller-v1', contentType: 'text/plain'
    }

    private String signatureEvidence() {
        'controller-v1'
    }

    def signatureAction() {
        render text: signatureEvidence(), contentType: 'text/plain'
    }

    def fieldAction() {
        render text: 'controller-v1', contentType: 'text/plain'
    }
"""
    return f"""package {PKG}

import grails.validation.ValidationException
import static org.springframework.http.HttpStatus.CREATED
import static org.springframework.http.HttpStatus.NOT_FOUND
import static org.springframework.http.HttpStatus.NO_CONTENT
import static org.springframework.http.HttpStatus.OK

class {name}Controller {{

    {name}Service {service}

    static allowedMethods = [save: 'POST', update: 'PUT', delete: 'DELETE']
{evidence}
    def index(Integer max) {{
        params.max = Math.min(max ?: 10, 100)
        respond {service}.list(params), model: [{prop}Count: {service}.count()]
    }}

    def show(Long id) {{
        respond {service}.get(id)
    }}

    def create() {{
        respond new {name}(params)
    }}

    def save({name} {prop}) {{
        if ({prop} == null) {{
            notFound()
            return
        }}
        try {{
            {service}.save({prop})
        }} catch (ValidationException ignored) {{
            respond {prop}.errors, view: 'create'
            return
        }}
        request.withFormat {{
            form multipartForm {{
                flash.message = message(
                    code: 'default.created.message',
                    args: [message(code: '{prop}.label', default: '{name}'), {prop}.id]
                )
                redirect {prop}
            }}
            '*' {{ respond {prop}, [status: CREATED] }}
        }}
    }}

    def edit(Long id) {{
        respond {service}.get(id)
    }}

    def update({name} {prop}) {{
        if ({prop} == null) {{
            notFound()
            return
        }}
        try {{
            {service}.save({prop})
        }} catch (ValidationException ignored) {{
            respond {prop}.errors, view: 'edit'
            return
        }}
        request.withFormat {{
            form multipartForm {{
                flash.message = message(
                    code: 'default.updated.message',
                    args: [message(code: '{prop}.label', default: '{name}'), {prop}.id]
                )
                redirect {prop}
            }}
            '*' {{ respond {prop}, [status: OK] }}
        }}
    }}

    def delete(Long id) {{
        if (id == null) {{
            notFound()
            return
        }}
        {service}.delete(id)
        request.withFormat {{
            form multipartForm {{
                flash.message = message(
                    code: 'default.deleted.message',
                    args: [message(code: '{prop}.label', default: '{name}'), id]
                )
                redirect action: 'index', method: 'GET'
            }}
            '*' {{ render status: NO_CONTENT }}
        }}
    }}

    protected void notFound() {{
        request.withFormat {{
            form multipartForm {{
                flash.message = message(
                    code: 'default.not.found.message',
                    args: [message(code: '{prop}.label', default: '{name}'), params.id]
                )
                redirect action: 'index', method: 'GET'
            }}
            '*' {{ render status: NOT_FOUND }}
        }}
    }}
}}
"""


def association_form_field(name: str) -> str:
    parent = BELONGS_TO.get(name)
    if not parent:
        return ""
    prop = decapitalize(name)
    parent_prop = decapitalize(parent)
    return f"""    <div class="fieldcontain">
        <label for="{parent_prop}.id">{parent}</label>
        <g:select id="{parent_prop}" name="{parent_prop}.id" from="${{{parent}.list()}}"
                  optionKey="id" optionValue="name" required=""
                  value="${{{prop}?.{parent_prop}?.id}}"/>
    </div>
"""


def view_index(name: str) -> str:
    prop = decapitalize(name)
    if USE_FIELDS:
        table = f'            <f:table collection="${{{prop}List}}"/>'
    else:
        table = f"""            <table>
                <thead>
                    <tr>
                        <th>Name</th>
                        <th>Description</th>
                        <th>Status</th>
                    </tr>
                </thead>
                <tbody>
                    <g:each in="${{{prop}List}}" var="{prop}">
                        <tr>
                            <td><g:link action="show" id="${{{prop}.id}}">${{{prop}.name}}</g:link></td>
                            <td>${{{prop}.description}}</td>
                            <td>${{{prop}.status}}</td>
                        </tr>
                    </g:each>
                </tbody>
            </table>"""
    return f"""<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${{message(code: '{prop}.label', default: '{name}')}}"/>
        <title><g:message code="default.list.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="list-{prop}" class="content scaffold-list" role="main">
            <h1><g:message code="default.list.label" args="[entityName]"/></h1>
            <g:if test="${{flash.message}}">
                <div class="message" role="status">${{flash.message}}</div>
            </g:if>
{table}
            <div class="pagination">
                <g:paginate total="${{{prop}Count ?: 0}}"/>
            </div>
            <g:link action="create">Create {name}</g:link>
        </div>
    </body>
</html>
"""


def view_show(name: str) -> str:
    prop = decapitalize(name)
    if USE_FIELDS:
        body = f'            <f:display bean="{prop}"/>'
    else:
        body = f"""            <ol class="property-list {prop}">
                <li>Name: ${{{prop}?.name}}</li>
                <li>Description: ${{{prop}?.description}}</li>
                <li>Status: ${{{prop}?.status}}</li>
            </ol>"""
    return f"""<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${{message(code: '{prop}.label', default: '{name}')}}"/>
        <title><g:message code="default.show.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="show-{prop}" class="content scaffold-show" role="main">
            <h1><g:message code="default.show.label" args="[entityName]"/></h1>
            <g:if test="${{flash.message}}">
                <div class="message" role="status">${{flash.message}}</div>
            </g:if>
{body}
            <g:form resource="${{this.{prop}}}" method="DELETE">
                <fieldset class="buttons">
                    <g:link action="edit" id="${{{prop}?.id}}">Edit</g:link>
                    <g:actionSubmit action="delete" value="${{message(code: 'default.button.delete.label', default: 'Delete')}}"
                                    onclick="return confirm('Are you sure?');"/>
                </fieldset>
            </g:form>
        </div>
    </body>
</html>
"""


def view_form(name: str) -> str:
    prop = decapitalize(name)
    extra = association_form_field(name)
    if USE_FIELDS:
        fields = f'    <f:all bean="{prop}"/>\n'
    else:
        fields = f"""    <div class="fieldcontain">
        <label for="name">Name</label>
        <g:textField name="name" value="${{{prop}?.name}}" required=""/>
    </div>
    <div class="fieldcontain">
        <label for="description">Description</label>
        <g:textArea name="description" value="${{{prop}?.description}}"/>
    </div>
    <div class="fieldcontain">
        <label for="status">Status</label>
        <g:select name="status" from="${{['ACTIVE', 'INACTIVE']}}" value="${{{prop}?.status}}"/>
    </div>
"""
    return f"""<g:hiddenField name="id" value="${{{prop}?.id}}"/>
<g:hiddenField name="version" value="${{{prop}?.version}}"/>
{fields}{extra}"""


def view_create(name: str) -> str:
    prop = decapitalize(name)
    return f"""<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${{message(code: '{prop}.label', default: '{name}')}}"/>
        <title><g:message code="default.create.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="create-{prop}" class="content scaffold-create" role="main">
            <h1><g:message code="default.create.label" args="[entityName]"/></h1>
            <g:if test="${{flash.message}}">
                <div class="message" role="status">${{flash.message}}</div>
            </g:if>
            <g:hasErrors bean="${{{prop}}}">
                <ul class="errors" role="alert">
                    <g:eachError bean="${{{prop}}}" var="error">
                        <li><g:message error="${{error}}"/></li>
                    </g:eachError>
                </ul>
            </g:hasErrors>
            <g:form controller="{prop}" action="save" method="POST">
                <fieldset class="form">
                    <g:render template="form"/>
                </fieldset>
                <fieldset class="buttons">
                    <g:submitButton name="create" class="save"
                                    value="${{message(code: 'default.button.create.label', default: 'Create')}}"/>
                </fieldset>
            </g:form>
        </div>
    </body>
</html>
"""


def view_edit(name: str) -> str:
    prop = decapitalize(name)
    return f"""<!DOCTYPE html>
<html>
    <head>
        <meta name="layout" content="main"/>
        <g:set var="entityName" value="${{message(code: '{prop}.label', default: '{name}')}}"/>
        <title><g:message code="default.edit.label" args="[entityName]"/></title>
    </head>
    <body>
        <div id="edit-{prop}" class="content scaffold-edit" role="main">
            <h1><g:message code="default.edit.label" args="[entityName]"/></h1>
            <g:if test="${{flash.message}}">
                <div class="message" role="status">${{flash.message}}</div>
            </g:if>
            <g:hasErrors bean="${{{prop}}}">
                <ul class="errors" role="alert">
                    <g:eachError bean="${{{prop}}}" var="error">
                        <li><g:message error="${{error}}"/></li>
                    </g:eachError>
                </ul>
            </g:hasErrors>
            <g:form controller="{prop}" action="update" method="PUT" id="${{{prop}?.id}}">
                <fieldset class="form">
                    <g:render template="form"/>
                </fieldset>
                <fieldset class="buttons">
                    <g:submitButton name="update" class="save"
                                    value="${{message(code: 'default.button.update.label', default: 'Update')}}"/>
                </fieldset>
            </g:form>
        </div>
    </body>
</html>
"""


def home_controller_source() -> str:
    return f"""package {PKG}

import java.beans.Introspector

class HomeController {{

    def index() {{
        def resources = ScaleArtefacts.NAMES.collect {{ String name ->
            String controller = Introspector.decapitalize(name)
            def service = grailsApplication.mainContext.getBean(controller + 'Service')
            [name: name, controller: controller, count: service.count()]
        }}
        [resources: resources]
    }}
}}
"""


def bootstrap_source() -> str:
    standalone = [name for name in DOMAINS if name not in BELONGS_TO]
    lines = [
        f"package {PKG}",
        "",
        "class BootStrap {",
        "",
        "    def init = { servletContext ->",
        "        System.setProperty('scale.bootstrap', 'bootstrap-v1')",
        "        Customer.withTransaction {",
        "            seed()",
        "        }",
        "    }",
        "",
        "    def destroy = {",
        "    }",
        "",
        "    private static void seed() {",
    ]
    for name in standalone:
        lines.append(f"        2.times {{ Integer index ->")
        lines.append(
            f"            new {name}(name: '{name} ' + (index + 1), status: 'ACTIVE').save(failOnError: true)"
        )
        lines.append("        }")
    for child, parent in BELONGS_TO.items():
        parent_prop = decapitalize(parent)
        lines.append(f"        {parent} {parent_prop}Parent = {parent}.findByName('{parent} 1')")
        lines.append("        2.times { Integer index ->")
        lines.append(
            f"            new {child}(name: '{child} ' + (index + 1), status: 'ACTIVE', {parent_prop}: {parent_prop}Parent).save(failOnError: true)"
        )
        lines.append("        }")
    lines.append("    }")
    lines.append("}")
    lines.append("")
    return "\n".join(lines)


def scale_artefacts_source() -> str:
    quoted = ",\n        ".join(f'"{name}"' for name in DOMAINS)
    extras = [
        "HomeController",
        "ProbeController",
        "UrlMappings",
        "ScaleTagLib",
        "ScaleInterceptor",
        "BootStrap",
    ]
    extra_lines = "\n        ".join(
        f'names.add(PACKAGE_NAME + ".{extra}");' for extra in extras
    )
    return f"""package {PKG};

import java.util.ArrayList;
import java.util.List;

/** Enumerates committed scale-fixture artefact class names for explicit Grails scanning. */
public final class ScaleArtefacts {{
    private ScaleArtefacts() {{
    }}

    public static final String PACKAGE_NAME = "{PKG}";

    public static final List<String> NAMES = List.of(
        {quoted}
    );

    /**
     * Returns domain, service, controller, and supporting artefact binary names.
     *
     * @return a non-null snapshot of class names the scale Application must load
     */
    public static List<String> allClassNames() {{
        final List<String> names = new ArrayList<>();
        for (final String name : NAMES) {{
            names.add(PACKAGE_NAME + "." + name);
            names.add(PACKAGE_NAME + "." + name + "Service");
            names.add(PACKAGE_NAME + ".$" + name + "ServiceImplementation");
            names.add(PACKAGE_NAME + "." + name + "Controller");
        }}
        {extra_lines}
        return List.copyOf(names);
    }}
}}
"""


def layout_source() -> str:
    links = "\n        ".join(
        f'<g:link controller="{decapitalize(name)}">{name}</g:link>' for name in DOMAINS
    )
    return f"""<!DOCTYPE html>
<html>
    <head>
        <title><g:layoutTitle default="Triumph Reload Grails Scale"/></title>
        <meta charset="utf-8"/>
        <g:layoutHead/>
    </head>
    <body>
        <nav>
            <g:link controller="home">Home</g:link>
            <g:link controller="probe" action="status">Probe</g:link>
        {links}
        </nav>
        <g:layoutBody/>
    </body>
</html>
"""


def home_view_source() -> str:
    return """<!DOCTYPE html>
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
"""


def generate() -> None:
    if len(DOMAINS) != 50:
        raise SystemExit(f"Expected 50 domains, found {len(DOMAINS)}")
    if len(set(DOMAINS)) != 50:
        raise SystemExit("Domain names must be unique")

    domain_dir = ROOT / "grails-app" / "domain" / PKG_DIR
    service_dir = ROOT / "grails-app" / "services" / PKG_DIR
    controller_dir = ROOT / "grails-app" / "controllers" / PKG_DIR
    init_dir = ROOT / "grails-app" / "init" / PKG_DIR
    views_dir = ROOT / "grails-app" / "views"

    for name in DOMAINS:
        write_text(domain_dir / f"{name}.groovy", domain_source(name))
        write_text(service_dir / f"{name}Service.groovy", service_source(name))
        write_text(controller_dir / f"{name}Controller.groovy", controller_source(name))
        folder = views_dir / decapitalize(name)
        write_text(folder / "index.gsp", view_index(name))
        write_text(folder / "show.gsp", view_show(name))
        write_text(folder / "create.gsp", view_create(name))
        write_text(folder / "edit.gsp", view_edit(name))
        write_text(folder / "_form.gsp", view_form(name))

    write_text(controller_dir / "HomeController.groovy", home_controller_source())
    write_text(init_dir / "BootStrap.groovy", bootstrap_source())
    write_text(init_dir / "ScaleArtefacts.java", scale_artefacts_source())
    write_text(views_dir / "layouts" / "main.gsp", layout_source())
    write_text(views_dir / "home" / "index.gsp", home_view_source())

    print(
        "generated domains={0} services={0} controllers={1} views={2} extras=5".format(
            len(DOMAINS),
            len(DOMAINS) + 1,
            len(DOMAINS) * 5 + 2,
        )
    )


if __name__ == "__main__":
    generate()
