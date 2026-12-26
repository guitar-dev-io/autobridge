// HID over GATT (BLE): the Mac advertises a HID service and the phone connects to it.
import CoreBluetooth
import Foundation

/// CoreBluetooth refuses the 16-bit form of the reserved HID numbers, so they are written in full.
private func sig(_ short: String) -> CBUUID {
    CBUUID(string: "0000\(short)-0000-1000-8000-00805F9B34FB")
}

final class BleLink: NSObject, Link, CBPeripheralManagerDelegate {
    private let descriptor: [UInt8]
    private var manager: CBPeripheralManager!
    private var input: CBMutableCharacteristic!
    private var services: [CBMutableService] = []
    private var subscribed: [CBCentral] = []
    private var queue: [Data] = []
    private var last = Data(repeating: 0, count: 31)

    init(descriptor: [UInt8]) {
        self.descriptor = descriptor
        super.init()
    }

    func start() {
        manager = CBPeripheralManager(delegate: self, queue: .main)
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        switch peripheral.state {
        case .poweredOn: publish()
        case .unauthorized: state("error", "Bluetooth is not allowed for this terminal")
        case .poweredOff: state("error", "Bluetooth is off")
        case .unsupported: state("error", "this Mac has no BLE peripheral role")
        default: break
        }
    }

    private func publish() {
        manager.removeAllServices()

        func fixed(_ uuid: String, _ value: [UInt8]) -> CBMutableCharacteristic {
            CBMutableCharacteristic(type: sig(uuid), properties: .read, value: Data(value),
                                    permissions: .readEncryptionRequired)
        }
        input = CBMutableCharacteristic(type: sig("2A4D"), properties: [.read, .notifyEncryptionRequired],
                                        value: nil, permissions: .readEncryptionRequired)
        // Report reference: report id 0 (the descriptor names none), type 1 = input.
        input.descriptors = [CBMutableDescriptor(type: sig("2908"), value: NSData(data: Data([0x00, 0x01])))]

        let hid = CBMutableService(type: sig("1812"), primary: true)
        hid.characteristics = [
            fixed("2A4A", [0x11, 0x01, 0x00, 0x02]),  // HID information: 1.11, normally connectable
            fixed("2A4B", descriptor),  // report map
            CBMutableCharacteristic(type: sig("2A4C"), properties: .writeWithoutResponse,
                                    value: nil, permissions: .writeEncryptionRequired),  // control point
            CBMutableCharacteristic(type: sig("2A4E"), properties: [.read, .writeWithoutResponse],
                                    value: nil, permissions: [.readEncryptionRequired, .writeEncryptionRequired]),
            input,
        ]
        // A HID host expects these two beside the HID service.
        let info = CBMutableService(type: sig("180A"), primary: true)
        info.characteristics = [
            // PnP id: source USB, vendor 0xFFFF (none assigned), product 0x00AB, version 1.
            fixed("2A50", [0x02, 0xFF, 0xFF, 0xAB, 0x00, 0x01, 0x00]),
        ]
        let battery = CBMutableService(type: sig("180F"), primary: true)
        battery.characteristics = [fixed("2A19", [100])]

        // Added one at a time, each after the one before is accepted.
        services = [info, battery, hid]
        manager.add(services.removeFirst())
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let error {
            state("error", "macOS refused service \(service.uuid): \(error.localizedDescription)")
        } else if !services.isEmpty {
            peripheral.add(services.removeFirst())
        } else {
            peripheral.startAdvertising([
                CBAdvertisementDataLocalNameKey: "LegacyLink Touch",
                CBAdvertisementDataServiceUUIDsKey: [CBUUID(string: "1812")],
            ])
        }
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        if let error { state("error", "cannot advertise: \(error.localizedDescription)") }
        else { state("advertising", "pair \"LegacyLink Touch\" in the phone's Bluetooth settings") }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral,
                           didSubscribeTo characteristic: CBCharacteristic) {
        guard characteristic.uuid == input.uuid else { return }
        subscribed.append(central)
        state("connected", "a host subscribed to input reports")
        send([UInt8](last))  // some hosts wait for a first report
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral,
                           didUnsubscribeFrom characteristic: CBCharacteristic) {
        subscribed.removeAll { $0.identifier == central.identifier }
        if subscribed.isEmpty {
            queue.removeAll()
            state("advertising", "the host disconnected")
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        // Only the values not fixed at publish time get here.
        let value = request.characteristic.uuid == input.uuid ? last : Data([0x01])  // report protocol
        guard request.offset <= value.count else {
            peripheral.respond(to: request, withResult: .invalidOffset)
            return
        }
        request.value = value.subdata(in: request.offset..<value.count)
        peripheral.respond(to: request, withResult: .success)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        if let first = requests.first { peripheral.respond(to: first, withResult: .success) }
    }

    func send(_ report: [UInt8]) {
        last = Data(report)
        guard !subscribed.isEmpty else { return }
        queue.append(last)
        flush()
    }

    private func flush() {
        while let next = queue.first {
            // False when the transmit queue is full; ...IsReady calls back.
            guard manager.updateValue(next, for: input, onSubscribedCentrals: nil) else { return }
            queue.removeFirst()
        }
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        flush()
    }

    // A BLE host connects to the Mac; there is nothing to list or dial from here.
    func devices() {}
    func connect(_ address: String) {}

    func disconnect() {
        queue.removeAll()
        manager?.stopAdvertising()
        manager?.removeAllServices()
    }
}
