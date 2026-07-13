// swift-tools-version: 5.9
// The swift-tools-version declares the minimum version of Swift required to build this package.

import PackageDescription

let package = Package(
    name: "realtime_audio",
    platforms: [
        .iOS("15.0"),
        .macOS("11.5")
    ],
    products: [
        .library(name: "realtime-audio", targets: ["realtime_audio"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "realtime_audio",
            dependencies: []
        )
    ]
)
