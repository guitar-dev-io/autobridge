// Makes this Mac a Bluetooth touch screen for the LegacyLink simulator. Not part of the app.
//
// Usage: legacylink-hid classic|ble <report descriptor as hex>
// stdin:  {"cmd":"report","hex":"..."} | {"cmd":"devices"} | {"cmd":"connect","address":"..."}
//         {"cmd":"disconnect"} | {"cmd":"quit"}
// stdout: {"event":"state","state":"...","detail":"..."} | {"event":"devices","devices":[...]}
import Foundation

func emit(_ event: [String: Any]) {
    guard let data = try? JSONSerialization.data(withJSONObject: event) else { return }
    FileHandle.standardOutput.write(data + Data([0x0A]))
}

func state(_ state: String, _ detail: String = "") {
    emit(["event": "state", "state": state, "detail": detail])
}

func bytes(fromHex hex: String) -> [UInt8]? {
    let digits = Array(hex)
    guard digits.count % 2 == 0 else { return nil }
    var out: [UInt8] = []
    for i in stride(from: 0, to: digits.count, by: 2) {
        guard let byte = UInt8(String(digits[i...i + 1]), radix: 16) else { return nil }
        out.append(byte)
    }
    return out
}

protocol Link: AnyObject {
    func start()
    func send(_ report: [UInt8])
    func devices()
    func connect(_ address: String)
    func disconnect()
}

let arguments = CommandLine.arguments
guard arguments.count == 3, let descriptor = bytes(fromHex: arguments[2]), !descriptor.isEmpty else {
    state("error", "usage: legacylink-hid classic|ble <descriptor hex>")
    exit(2)
}
let link: Link
switch arguments[1] {
case "classic": link = ClassicLink(descriptor: descriptor)
case "ble": link = BleLink(descriptor: descriptor)
default:
    state("error", "unknown transport \(arguments[1])")
    exit(2)
}

// Bluetooth callbacks arrive on the main run loop, so commands are handled there too.
Thread.detachNewThread {
    while let line = readLine() {
        guard let data = line.data(using: .utf8),
              let message = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let cmd = message["cmd"] as? String else { continue }
        if cmd == "quit" { break }
        DispatchQueue.main.async {
            switch cmd {
            case "report":
                if let report = bytes(fromHex: message["hex"] as? String ?? "") { link.send(report) }
            case "devices": link.devices()
            case "connect": link.connect(message["address"] as? String ?? "")
            case "disconnect": link.disconnect()
            default: break
            }
        }
    }
    // The simulator quit or went away. Queued reports go out first.
    DispatchQueue.main.async {
        link.disconnect()
        exit(0)
    }
}
link.start()
RunLoop.main.run()
