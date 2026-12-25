// swift-tools-version: 6.0
import PackageDescription

let kits: [Target.Dependency] = [
    .product(name: "BeebeebAccountKit", package: "apple-kit"),
    .product(name: "BeebeebUIKit", package: "apple-kit"),
]
// One module per area. Areas never depend on each other, on DriveLive or on core.
// Areas/Photos is the module PhotosArea: "Photos" is Apple's PhotoKit.
let areas = ["Shell", "Entry", "Lock", "FirstRun", "Files", "Add", "PreviewMedia", "PreviewDocs", "Photos", "Backup",
             "Sharing", "Requests", "Settings", "Tools", "Account", "Linking", "Purchase"]

let targets: [Target] = [
    .target(name: "DriveCore", dependencies: [.product(name: "BeebeebAccountKit", package: "apple-kit")], path: "Core"),
    .target(name: "DriveKit", dependencies: ["DriveCore"] + kits, path: "Kit"),
] + areas.map {
    .target(name: $0 == "Photos" ? "PhotosArea" : $0, dependencies: ["DriveCore", "DriveKit"] + kits, path: "Areas/\($0)")
}

let package = Package(
    name: "Drive",
    platforms: [.iOS("26.2")],
    products: targets.map { .library(name: $0.name, targets: [$0.name]) },
    dependencies: [.package(path: ".deps/apple-kit")],
    targets: targets,
    swiftLanguageModes: [.v5]
)
