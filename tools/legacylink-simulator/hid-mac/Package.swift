// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "legacylink-hid",
    platforms: [.macOS(.v13)],
    targets: [
        .executableTarget(
            name: "legacylink-hid",
            exclude: ["Info.plist"],
            // macOS ends a program that opens Bluetooth without a usage string; a command line
            // tool carries its Info.plist inside the binary.
            linkerSettings: [.unsafeFlags([
                "-Xlinker", "-sectcreate", "-Xlinker", "__TEXT", "-Xlinker", "__info_plist",
                "-Xlinker", "Sources/legacylink-hid/Info.plist",
            ])]
        )
    ]
)
