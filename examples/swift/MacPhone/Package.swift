// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "MacPhone",
    platforms: [.macOS(.v14)],
    dependencies: [
        .package(path: "../../../ios/TetherCore"),
    ],
    targets: [
        .executableTarget(
            name: "MacPhone",
            dependencies: ["TetherCore"]
        ),
    ]
)
