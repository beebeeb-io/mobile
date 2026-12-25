# Beebeeb for iPhone, native

SwiftUI, iOS 26.2. It replaces the React Native app as one update: same bundle ids, app group and keychain groups.

- `scripts/build.sh core | live | live-check <Folder> | sim | device | test`; `scripts/typecheck.sh <Area|all>` for one package target.
- `scripts/deps.sh` puts apple-kit (`applekit.rev`), core (`core.rev`) and expo-sqlite's SQLite in `.deps/`.
- `Package.swift`: DriveCore, DriveKit and one module per area. `project.yml`: the app, its three extensions and `DriveLive`,
  the only code that touches core and today's Swift (`../modules`, `../targets`, `../ios`, compiled where it lies).
- Server: Info.plist `BBApiBase`, localhost in Debug. `API_BASE=http://localhost:3121 scripts/build.sh sim` for another one.
- Version and build number: `project.yml`, once.
