// Bluetooth Classic HID device over IOBluetooth: an SDP record, and two L2CAP channels that the
// Mac opens to the phone. macOS keeps the listening side of HID for itself, so the Mac has to dial.
import Foundation
import IOBluetooth

private let controlPSM: BluetoothL2CAPPSM = 0x0011
private let interruptPSM: BluetoothL2CAPPSM = 0x0013

final class ClassicLink: NSObject, Link, IOBluetoothL2CAPChannelDelegate {
    private let descriptor: [UInt8]
    private var record: IOBluetoothSDPServiceRecord?
    private var device: IOBluetoothDevice?
    private var control: IOBluetoothL2CAPChannel?
    private var interrupt: IOBluetoothL2CAPChannel?

    init(descriptor: [UInt8]) {
        self.descriptor = descriptor
        super.init()
    }

    func start() {
        record = IOBluetoothSDPServiceRecord.publishedServiceRecord(with: serviceRecord())
        guard record != nil else {
            state("error", "could not publish the HID service record; is Bluetooth on and allowed?")
            return
        }
        state("ready", "pair the phone with this Mac, then pick it and connect")
        devices()
    }

    func devices() {
        let paired = (IOBluetoothDevice.pairedDevices() as? [IOBluetoothDevice]) ?? []
        emit(["event": "devices", "devices": paired.map {
            ["address": $0.addressString ?? "", "name": $0.nameOrAddress ?? ""]
        }])
    }

    func connect(_ address: String) {
        disconnect()
        guard let target = IOBluetoothDevice(addressString: address) else {
            state("error", "no such device: \(address)")
            return
        }
        state("connecting", target.nameOrAddress ?? address)
        let link = target.openConnection()
        guard link == kIOReturnSuccess else { return fail("open connection", link) }
        device = target

        var channel: IOBluetoothL2CAPChannel?
        var result = target.openL2CAPChannelSync(&channel, withPSM: controlPSM, delegate: self)
        guard result == kIOReturnSuccess else { return fail("open HID control channel", result) }
        control = channel

        channel = nil
        result = target.openL2CAPChannelSync(&channel, withPSM: interruptPSM, delegate: self)
        guard result == kIOReturnSuccess else { return fail("open HID interrupt channel", result) }
        interrupt = channel
        state("connected", target.nameOrAddress ?? address)
    }

    private func fail(_ step: String, _ code: IOReturn) {
        disconnect()
        state("error", "\(step) failed: 0x\(String(UInt32(bitPattern: code), radix: 16))")
    }

    func disconnect() {
        let was = device
        // Cleared first: closing calls back into l2capChannelClosed.
        device = nil
        let channels = [interrupt, control]
        interrupt = nil
        control = nil
        channels.forEach { _ = $0?.close() }
        if was != nil { state("disconnected") }
    }

    func send(_ report: [UInt8]) {
        // 0xA1: HIDP DATA, input report.
        guard let channel = interrupt else { return }
        write([0xA1] + report, to: channel)
    }

    private func write(_ message: [UInt8], to channel: IOBluetoothL2CAPChannel) {
        var buffer = message
        let result = buffer.withUnsafeMutableBytes {
            channel.writeSync($0.baseAddress, length: UInt16($0.count))
        }
        if result != kIOReturnSuccess { fail("send", result) }
    }

    /// The phone asks a few things on the control channel and waits for an answer.
    func l2capChannelData(_ l2capChannel: IOBluetoothL2CAPChannel!,
                          data pointer: UnsafeMutableRawPointer!, length: Int) {
        guard let channel = l2capChannel, channel.psm == controlPSM, length > 0 else { return }
        let header = pointer.load(as: UInt8.self)
        switch header >> 4 {
        case 0x4: write([0xA1] + [UInt8](repeating: 0, count: 31), to: channel)  // GET_REPORT
        case 0x5, 0x7, 0x9: write([0x00], to: channel)  // SET_REPORT, _PROTOCOL, _IDLE
        case 0x1: disconnect()  // HID_CONTROL, e.g. virtual cable unplug
        default: write([0x03], to: channel)  // unsupported request
        }
    }

    func l2capChannelClosed(_ l2capChannel: IOBluetoothL2CAPChannel!) {
        if device != nil { disconnect() }
    }

    /// The HID profile's SDP record, in the dictionary form IOBluetooth takes.
    private func serviceRecord() -> [AnyHashable: Any] {
        func uuid(_ value: UInt16) -> Data {
            Data([UInt8(value >> 8), UInt8(value & 0xFF)])
        }
        func number(_ value: Int, size: Int = 2) -> [String: Any] {
            ["DataElementType": 1, "DataElementSize": size, "DataElementValue": value]
        }
        func flag(_ value: Bool) -> [String: Any] {
            ["DataElementType": 5, "DataElementValue": value]
        }
        let report: [String: Any] = ["DataElementType": 4, "DataElementValue": Data(descriptor)]
        return [
            "0001 - ServiceClassIDList": [uuid(0x1124)],
            "0004 - ProtocolDescriptorList": [[uuid(0x0100), number(Int(controlPSM))], [uuid(0x0011)]],
            "0005 - BrowseGroupList": [uuid(0x1002)],
            "0006 - LanguageBaseAttributeIDList": [number(0x656E), number(0x006A), number(0x0100)],
            "0009 - BluetoothProfileDescriptorList": [[uuid(0x1124), number(0x0101)]],
            "000D - AdditionalProtocolDescriptorLists": [
                [[uuid(0x0100), number(Int(interruptPSM))], [uuid(0x0011)]]
            ],
            "0100 - ServiceName": "AutoBridge LegacyLink Touch",
            "0201 - HIDParserVersion": number(0x0111),
            "0202 - HIDDeviceSubclass": number(0x80, size: 1),
            "0203 - HIDCountryCode": number(0, size: 1),
            "0204 - HIDVirtualCable": flag(true),
            "0205 - HIDReconnectInitiate": flag(true),
            "0206 - HIDDescriptorList": [[number(0x22, size: 1), report]],
            "0207 - HIDLANGIDBaseList": [[number(0x0409), number(0x0100)]],
            "020E - HIDBootDevice": flag(false),
        ]
    }
}
