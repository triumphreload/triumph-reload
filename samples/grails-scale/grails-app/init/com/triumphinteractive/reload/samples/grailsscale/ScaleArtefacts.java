package com.triumphinteractive.reload.samples.grailsscale;

import java.util.ArrayList;
import java.util.List;

/** Enumerates committed scale-fixture artefact class names for explicit Grails scanning. */
public final class ScaleArtefacts {
    private ScaleArtefacts() {
    }

    public static final String PACKAGE_NAME = "com.triumphinteractive.reload.samples.grailsscale";

    public static final List<String> NAMES = List.of(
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
        "Company"
    );

    /**
     * Returns domain, service, controller, and supporting artefact binary names.
     *
     * @return a non-null snapshot of class names the scale Application must load
     */
    public static List<String> allClassNames() {
        final List<String> names = new ArrayList<>();
        for (final String name : NAMES) {
            names.add(PACKAGE_NAME + "." + name);
            names.add(PACKAGE_NAME + "." + name + "Service");
            names.add(PACKAGE_NAME + ".$" + name + "ServiceImplementation");
            names.add(PACKAGE_NAME + "." + name + "Controller");
        }
        names.add(PACKAGE_NAME + ".HomeController");
        names.add(PACKAGE_NAME + ".ProbeController");
        names.add(PACKAGE_NAME + ".UrlMappings");
        names.add(PACKAGE_NAME + ".ScaleTagLib");
        names.add(PACKAGE_NAME + ".ScaleInterceptor");
        names.add(PACKAGE_NAME + ".BootStrap");
        return List.copyOf(names);
    }
}
