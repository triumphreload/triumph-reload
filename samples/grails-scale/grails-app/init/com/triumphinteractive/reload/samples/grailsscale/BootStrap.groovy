package com.triumphinteractive.reload.samples.grailsscale

class BootStrap {

    def init = { servletContext ->
        System.setProperty('scale.bootstrap', 'bootstrap-v1')
        Customer.withTransaction {
            seed()
        }
    }

    def destroy = {
    }

    private static void seed() {
        2.times { Integer index ->
            new Customer(name: 'Customer ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Supplier(name: 'Supplier ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new ProductCategory(name: 'ProductCategory ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Warehouse(name: 'Warehouse ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new PurchaseOrder(name: 'PurchaseOrder ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new SalesOrder(name: 'SalesOrder ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Invoice(name: 'Invoice ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Payment(name: 'Payment ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Shipment(name: 'Shipment ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Department(name: 'Department ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Address(name: 'Address ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Contact(name: 'Contact ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Account(name: 'Account ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new LedgerEntry(name: 'LedgerEntry ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new TaxRate(name: 'TaxRate ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Discount(name: 'Discount ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new PriceList(name: 'PriceList ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new WorkOrder(name: 'WorkOrder ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Machine(name: 'Machine ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new MaintenanceLog(name: 'MaintenanceLog ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new QualityCheck(name: 'QualityCheck ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new BatchLot(name: 'BatchLot ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new SerialNumber(name: 'SerialNumber ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Carrier(name: 'Carrier ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Route(name: 'Route ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Location(name: 'Location ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Asset(name: 'Asset ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Contract(name: 'Contract ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Project(name: 'Project ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new TaskItem(name: 'TaskItem ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new TimeEntry(name: 'TimeEntry ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new NoteEntry(name: 'NoteEntry ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Attachment(name: 'Attachment ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new AuditEvent(name: 'AuditEvent ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Notification(name: 'Notification ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Role(name: 'Role ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Permission(name: 'Permission ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new UserProfile(name: 'UserProfile ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Setting(name: 'Setting ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new ReportJob(name: 'ReportJob ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        2.times { Integer index ->
            new Company(name: 'Company ' + (index + 1), status: 'ACTIVE').save(failOnError: true)
        }
        PurchaseOrder purchaseOrderParent = PurchaseOrder.findByName('PurchaseOrder 1')
        2.times { Integer index ->
            new PurchaseOrderLine(name: 'PurchaseOrderLine ' + (index + 1), status: 'ACTIVE', purchaseOrder: purchaseOrderParent).save(failOnError: true)
        }
        SalesOrder salesOrderParent = SalesOrder.findByName('SalesOrder 1')
        2.times { Integer index ->
            new SalesOrderLine(name: 'SalesOrderLine ' + (index + 1), status: 'ACTIVE', salesOrder: salesOrderParent).save(failOnError: true)
        }
        Invoice invoiceParent = Invoice.findByName('Invoice 1')
        2.times { Integer index ->
            new InvoiceLine(name: 'InvoiceLine ' + (index + 1), status: 'ACTIVE', invoice: invoiceParent).save(failOnError: true)
        }
        Shipment shipmentParent = Shipment.findByName('Shipment 1')
        2.times { Integer index ->
            new ShipmentLine(name: 'ShipmentLine ' + (index + 1), status: 'ACTIVE', shipment: shipmentParent).save(failOnError: true)
        }
        PriceList priceListParent = PriceList.findByName('PriceList 1')
        2.times { Integer index ->
            new PriceListItem(name: 'PriceListItem ' + (index + 1), status: 'ACTIVE', priceList: priceListParent).save(failOnError: true)
        }
        WorkOrder workOrderParent = WorkOrder.findByName('WorkOrder 1')
        2.times { Integer index ->
            new WorkOrderStep(name: 'WorkOrderStep ' + (index + 1), status: 'ACTIVE', workOrder: workOrderParent).save(failOnError: true)
        }
        Department departmentParent = Department.findByName('Department 1')
        2.times { Integer index ->
            new Employee(name: 'Employee ' + (index + 1), status: 'ACTIVE', department: departmentParent).save(failOnError: true)
        }
        Warehouse warehouseParent = Warehouse.findByName('Warehouse 1')
        2.times { Integer index ->
            new InventoryItem(name: 'InventoryItem ' + (index + 1), status: 'ACTIVE', warehouse: warehouseParent).save(failOnError: true)
        }
        ProductCategory productCategoryParent = ProductCategory.findByName('ProductCategory 1')
        2.times { Integer index ->
            new Product(name: 'Product ' + (index + 1), status: 'ACTIVE', productCategory: productCategoryParent).save(failOnError: true)
        }
    }
}
