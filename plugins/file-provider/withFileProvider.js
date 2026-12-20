const { withXcodeProject, withEntitlementsPlist, withInfoPlist } = require('@expo/config-plugins');
const path = require('path');
const fs = require('fs');
const { normalizeUniffiGroup } = require('../lib/extension-target');

const EXTENSION_NAME = 'BeebeebFileProvider';
const EXTENSION_BUNDLE_ID = 'io.beebeeb.app.file-provider';
const APP_GROUP = 'group.io.beebeeb.shared';
const TEAM_ID = 'R8352WDJJR';
// Task 1722 round 4 (Guus 2026-10-15, Q3 "Yes, own keychain group"): the
// no-prompt Files key lives in its own keychain access group, entitled ONLY
// to the main app and this extension. The Share extension
// (withShareExtension.js) and the widget (withWidget.js) never get it.
// Keep `io.beebeeb.shared` FIRST: it stays the default group for keychain
// adds that name no group. `BeebeebKeychainCore.filesAccessGroup` is the
// resolved value ("R8352WDJJR.io.beebeeb.files").
const SHARED_KEYCHAIN_GROUP = '$(AppIdentifierPrefix)io.beebeeb.shared';
const FILES_KEYCHAIN_GROUP = '$(AppIdentifierPrefix)io.beebeeb.files';
const APP_KEYCHAIN_ACCESS_GROUPS = [SHARED_KEYCHAIN_GROUP, FILES_KEYCHAIN_GROUP];
const EXTENSION_KEYCHAIN_ACCESS_GROUPS = [SHARED_KEYCHAIN_GROUP, FILES_KEYCHAIN_GROUP];

/** The extension's entitlements file, as `expo prebuild` writes it. */
function extensionEntitlementsPlist() {
  return `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>com.apple.security.application-groups</key>
  <array>
    <string>${APP_GROUP}</string>
  </array>
  <key>keychain-access-groups</key>
  <array>
${EXTENSION_KEYCHAIN_ACCESS_GROUPS.map((group) => `    <string>${group}</string>`).join('\n')}
  </array>
</dict>
</plist>`;
}
// Canonical File Provider extension sources live in `targets/file-provider/`
// (task 0561 Fork A1). This list MUST match the BeebeebFileProvider sources
// wired in ios/Beebeeb.xcodeproj/project.pbxproj. The principal class is
// `FileProviderExtension` (see Info.plist below). The older divergent
// `plugins/file-provider/*.swift` tree (principal class `BeebeebFileProvider`)
// was deleted — a prebuild that re-wired it produced a non-loading extension
// (principal-class mismatch).
const SOURCE_FILES = [
  'FileProviderExtension.swift',
  'FileProviderItem.swift',
  'FileProviderEnumerator.swift',
  'CacheManager.swift',
  'ApiClient.swift',
  'CryptoBridge.swift',
  'BeebeebKeychainCore.swift',
  'Constants.swift',
  'SyncEngine.swift',
  // Task 1594 round 5 (Codex P1, project.pbxproj:809): rounds 3/4 added both
  // of these files to the BeebeebFileProvider target by hand-editing the
  // committed project.pbxproj directly, but never added them here — so an
  // `expo prebuild --clean` (which rebuilds this target's whole Sources
  // phase from SOURCE_FILES alone, see `ensureExtensionWiring` below) would
  // have silently dropped both, breaking the next build with "cannot find
  // type 'CachedHandleIdentity'/'AccountMismatchDetection' in scope."
  'CachedHandleIdentity.swift',
  'AccountMismatchDetection.swift',
  // client-version-commitment 41: a move reads the current name; also compiled by the native test bundle.
  'MoveName.swift',
];
// PlaintextStorageProtection.swift (pre-mortem 12 / task 0300) and
// RuntimeTrace.swift (diagnostics, task 8170a56) live outside
// targets/file-provider/ (at modules/beebeeb-crypto/ios/), so they can't go
// through SOURCE_FILES' `../targets/file-provider/${file}` path template.
// Constants.swift calls `PlaintextStorageProtection.protect(dir)`, and
// PlaintextStorageProtection itself calls `RuntimeTrace.event(...)`, so both
// must compile directly into the BeebeebFileProvider target's own Sources
// build phase. The extension has no Podfile target of its own (it isn't
// listed in ios/Podfile), so unlike the app/Share targets it never links the
// BeebeebCrypto pod that would otherwise pick these files up for free via
// CocoaPods' `**/*.swift` podspec glob.
//
// Wired the same way as `beebeeb_uniffi.swift` below: an explicit
// path+name entry, resolved relative to `ios/` (this group has no `path` of
// its own, so it inherits the main group's location), added to both
// EXTENSION_FILES (Xcode group visibility) and to `sourceBuildFiles` in
// `ensureExtensionWiring` (actually compiled). Task 1308a found these two
// hand-wired directly into project.pbxproj outside any generator — a
// `--clean` prebuild silently dropped that hand wiring and broke the build;
// this generator entry is the durable fix so `expo prebuild --clean` +
// `scripts/restore-vendored-ios.sh` reproduces a building ios/ with NO
// manual pbxproj edits.
// ProvenanceHeaders.swift (task 1439, writer-provenance upload headers) is
// ALSO used by this extension's ApiClient.swift / SyncEngine.swift, and hits
// the exact same "no Podfile target of its own" gap as the two files above —
// added here rather than left hand-wired in project.pbxproj (found missing
// from a from-scratch `expo prebuild --clean` while verifying the iOS 27
// UIScene-lifecycle fix; the committed pbxproj had it wired by hand, which a
// clean prebuild silently drops, same failure mode this file already
// documents for PlaintextStorageProtection/RuntimeTrace).
const CRYPTO_SHARED_FILES = [
  {
    path: '../modules/beebeeb-crypto/ios/PlaintextStorageProtection.swift',
    name: 'PlaintextStorageProtection.swift',
  },
  { path: '../modules/beebeeb-crypto/ios/RuntimeTrace.swift', name: 'RuntimeTrace.swift' },
  { path: '../modules/beebeeb-crypto/ios/ProvenanceHeaders.swift', name: 'ProvenanceHeaders.swift' },
  // Task 1962 round 5: shared with the app and the Share extension.
  { path: '../modules/beebeeb-crypto/ios/LegacyURLCacheCleanup.swift', name: 'LegacyURLCacheCleanup.swift' },
];
const EXTENSION_FILES = [
  ...SOURCE_FILES.map((file) => ({
    path: `../targets/file-provider/${file}`,
    name: file,
    fileType: 'sourcecode.swift',
    buildPhase: 'PBXSourcesBuildPhase',
  })),
  ...CRYPTO_SHARED_FILES.map((file) => ({
    ...file,
    fileType: 'sourcecode.swift',
    buildPhase: 'PBXSourcesBuildPhase',
  })),
  {
    path: 'Beebeeb/beebeeb_uniffi.swift',
    name: 'beebeeb_uniffi.swift',
    fileType: 'sourcecode.swift',
    buildPhase: 'PBXSourcesBuildPhase',
  },
  {
    path: `${EXTENSION_NAME}/Info.plist`,
    name: 'Info.plist',
    fileType: 'text.plist.xml',
  },
  {
    path: `${EXTENSION_NAME}/${EXTENSION_NAME}.entitlements`,
    name: `${EXTENSION_NAME}.entitlements`,
    fileType: 'text.plist.entitlements',
  },
];

function unique(items) {
  return [...new Set(items.filter(Boolean))];
}

function section(project, name) {
  if (!project.hash.project.objects[name]) {
    project.hash.project.objects[name] = {};
  }
  return project.hash.project.objects[name];
}

function addCommented(sectionObject, uuid, object, comment) {
  sectionObject[uuid] = object;
  sectionObject[`${uuid}_comment`] = comment;
}

function findObject(sectionObject, predicate) {
  return Object.entries(sectionObject).find(([key, value]) => {
    return !key.endsWith('_comment') && predicate(value, key);
  });
}

function getProjectObject(project) {
  const projectSection = project.pbxProjectSection();
  return findObject(projectSection, (value) => value.isa === 'PBXProject')?.[1];
}

function getMainGroup(project) {
  const projectObject = getProjectObject(project);
  if (!projectObject?.mainGroup) return null;
  return project.getPBXGroupByKey(projectObject.mainGroup);
}

function ensureFileReference(project, file) {
  const fileReferences = section(project, 'PBXFileReference');
  const existing = findObject(fileReferences, (value) => value.path === file.path);
  if (existing) return existing[0];

  const uuid = project.generateUuid();
  addCommented(
    fileReferences,
    uuid,
    {
      isa: 'PBXFileReference',
      fileEncoding: 4,
      lastKnownFileType: file.fileType,
      name: file.name,
      path: file.path,
      sourceTree: '"<group>"',
    },
    file.name,
  );
  return uuid;
}

// A PBXBuildFile belongs to exactly ONE build phase — dedupe only within the
// uuids already owned by the target being wired (`ownedUuids`), never globally
// by fileRef: the app + Share targets also compile beebeeb_uniffi.swift and
// link BeebeebCore.xcframework, and this mod runs LAST (mods execute in
// reverse registration order), so a global match reuses THEIR build file and
// Xcodeproj then refuses to save the project during pod install (task 1305).
function ensureBuildFile(project, fileRef, comment, settings, ownedUuids) {
  const buildFiles = section(project, 'PBXBuildFile');
  const existing = findObject(
    buildFiles,
    (value, key) =>
      value.fileRef === fileRef &&
      (!ownedUuids || ownedUuids.has(key)) &&
      (!settings || JSON.stringify(value.settings) === JSON.stringify(settings)),
  );
  if (existing) return existing[0];

  const uuid = project.generateUuid();
  const buildFile = {
    isa: 'PBXBuildFile',
    fileRef,
  };
  if (settings) buildFile.settings = settings;
  addCommented(buildFiles, uuid, buildFile, comment);
  return uuid;
}

function ensureGroup(project) {
  const groups = section(project, 'PBXGroup');
  const existing = findObject(groups, (value) => value.name === EXTENSION_NAME);
  const children = EXTENSION_FILES.map((file) => ({
    value: ensureFileReference(project, file),
    comment: file.name,
  }));

  if (existing) {
    const group = existing[1];
    const existingChildren = new Set((group.children || []).map((child) => child.value));
    group.children = [...(group.children || [])];
    for (const child of children) {
      if (!existingChildren.has(child.value)) group.children.push(child);
    }
    return existing[0];
  }

  const uuid = project.generateUuid();
  addCommented(
    groups,
    uuid,
    {
      isa: 'PBXGroup',
      children,
      name: EXTENSION_NAME,
      sourceTree: '"<group>"',
    },
    EXTENSION_NAME,
  );

  const mainGroup = getMainGroup(project);
  if (mainGroup && !mainGroup.children?.some((child) => child.value === uuid)) {
    mainGroup.children = mainGroup.children || [];
    mainGroup.children.push({ value: uuid, comment: EXTENSION_NAME });
  }

  return uuid;
}

function ensureProductReference(project) {
  const fileReferences = section(project, 'PBXFileReference');
  const productPath = `${EXTENSION_NAME}.appex`;
  const existing = findObject(fileReferences, (value) => value.path === productPath);
  if (existing) return existing[0];

  const uuid = project.generateUuid();
  addCommented(
    fileReferences,
    uuid,
    {
      isa: 'PBXFileReference',
      explicitFileType: '"wrapper.app-extension"',
      includeInIndex: 0,
      path: productPath,
      sourceTree: 'BUILT_PRODUCTS_DIR',
    },
    productPath,
  );

  const productsGroup = project.pbxGroupByName('Products');
  if (productsGroup && !productsGroup.children?.some((child) => child.value === uuid)) {
    productsGroup.children = productsGroup.children || [];
    productsGroup.children.push({ value: uuid, comment: productPath });
  }

  return uuid;
}

function ensureBuildPhase(project, target, phaseType, phaseName, files = []) {
  const phases = section(project, phaseType);
  const existingPhaseRef = target.buildPhases?.find((phase) => phase.comment === phaseName);
  const existingPhase = existingPhaseRef ? phases[existingPhaseRef.value] : null;
  const phaseUuid = existingPhaseRef?.value || project.generateUuid();
  const phase = existingPhase || {
    isa: phaseType,
    buildActionMask: 2147483647,
    files: [],
    runOnlyForDeploymentPostprocessing: 0,
  };

  const existingFiles = new Set((phase.files || []).map((file) => file.value));
  phase.files = phase.files || [];
  for (const file of files) {
    if (!existingFiles.has(file.value)) phase.files.push(file);
  }

  if (!existingPhase) {
    addCommented(phases, phaseUuid, phase, phaseName);
    target.buildPhases = target.buildPhases || [];
    target.buildPhases.push({ value: phaseUuid, comment: phaseName });
  }

  return phaseUuid;
}

function ensureExtensionBuildConfigurations(project) {
  const buildConfigurations = section(project, 'XCBuildConfiguration');
  const configListSection = section(project, 'XCConfigurationList');
  const existing = findObject(
    configListSection,
    (_value, key) => configListSection[`${key}_comment`] === `Build configuration list for PBXNativeTarget "${EXTENSION_NAME}"`,
  );
  if (existing) return existing[0];

  const createConfig = (name, debug) => {
    const uuid = project.generateUuid();
    // The File Provider target compiles beebeeb_uniffi.swift, which does
    // `import beebeeb_uniffiFFI`. That module is only resolvable when the
    // BeebeebCore.xcframework's per-slice Headers dir is on HEADER_SEARCH_PATHS
    // and its module.modulemap is fed to Clang via `-Xcc -fmodule-map-file`.
    // The app target and the Share extension both carry these flags; without
    // them the File Provider target fails to compile (the diagnosed root cause
    // of Beebeeb never appearing in Files.app). Mirror the Share extension's
    // exact per-sdk flags. Append to (don't clobber) the EXPO_CONFIGURATION
    // define on OTHER_SWIFT_FLAGS.
    const expoDefine = debug ? 'EXPO_CONFIGURATION_DEBUG' : 'EXPO_CONFIGURATION_RELEASE';
    const moduleMapDevice =
      '$(PROJECT_DIR)/BeebeebCore.xcframework/ios-arm64/Headers/module.modulemap';
    const moduleMapSim =
      '$(PROJECT_DIR)/BeebeebCore.xcframework/ios-arm64_x86_64-simulator/Headers/module.modulemap';
    const buildSettings = {
      ALWAYS_SEARCH_USER_PATHS: 'NO',
      APPLICATION_EXTENSION_API_ONLY: 'YES',
      CLANG_ENABLE_MODULES: 'YES',
      CODE_SIGN_ENTITLEMENTS: `${EXTENSION_NAME}/${EXTENSION_NAME}.entitlements`,
      CURRENT_PROJECT_VERSION: 1,
      DEVELOPMENT_TEAM: TEAM_ID,
      FRAMEWORK_SEARCH_PATHS: ['"$(inherited)"', '"$(PROJECT_DIR)"'],
      '"HEADER_SEARCH_PATHS[sdk=iphoneos*]"': [
        '"$(inherited)"',
        '"\\"$(PROJECT_DIR)/BeebeebCore.xcframework/ios-arm64/Headers\\""',
      ],
      '"HEADER_SEARCH_PATHS[sdk=iphonesimulator*]"': [
        '"$(inherited)"',
        '"\\"$(PROJECT_DIR)/BeebeebCore.xcframework/ios-arm64_x86_64-simulator/Headers\\""',
      ],
      INFOPLIST_FILE: `${EXTENSION_NAME}/Info.plist`,
      IPHONEOS_DEPLOYMENT_TARGET: 16.0,
      LD_RUNPATH_SEARCH_PATHS: '"$(inherited) @executable_path/Frameworks @executable_path/../../Frameworks"',
      MARKETING_VERSION: '1.0.0',
      OTHER_SWIFT_FLAGS: `"$(inherited) -D ${expoDefine}"`,
      '\"OTHER_SWIFT_FLAGS[sdk=iphoneos*]\"': `"$(inherited) -D ${expoDefine} -Xcc -fmodule-map-file=\\"${moduleMapDevice}\\""`,
      '\"OTHER_SWIFT_FLAGS[sdk=iphonesimulator*]\"': `"$(inherited) -D ${expoDefine} -Xcc -fmodule-map-file=\\"${moduleMapSim}\\""`,
      PRODUCT_BUNDLE_IDENTIFIER: EXTENSION_BUNDLE_ID,
      PRODUCT_NAME: '"$(TARGET_NAME)"',
      SKIP_INSTALL: 'YES',
      SWIFT_VERSION: 5.0,
      TARGETED_DEVICE_FAMILY: '"1,2"',
    };
    if (debug) {
      buildSettings.GCC_PREPROCESSOR_DEFINITIONS = ['"DEBUG=1"', '"$(inherited)"'];
      buildSettings.SWIFT_OPTIMIZATION_LEVEL = '"-Onone"';
    }

    addCommented(buildConfigurations, uuid, { isa: 'XCBuildConfiguration', buildSettings, name }, name);
    return uuid;
  };

  const debugUuid = createConfig('Debug', true);
  const releaseUuid = createConfig('Release', false);
  const configListUuid = project.generateUuid();
  addCommented(
    configListSection,
    configListUuid,
    {
      isa: 'XCConfigurationList',
      buildConfigurations: [
        { value: debugUuid, comment: 'Debug' },
        { value: releaseUuid, comment: 'Release' },
      ],
      defaultConfigurationIsVisible: 0,
      defaultConfigurationName: 'Release',
    },
    `Build configuration list for PBXNativeTarget "${EXTENSION_NAME}"`,
  );
  return configListUuid;
}

function ensureTarget(project) {
  const nativeTargets = section(project, 'PBXNativeTarget');
  const productReference = ensureProductReference(project);
  const buildConfigurationList = ensureExtensionBuildConfigurations(project);
  const existing = findObject(nativeTargets, (value) => value.name === EXTENSION_NAME);
  if (existing) {
    const target = existing[1];
    target.buildConfigurationList = buildConfigurationList;
    target.buildConfigurationList_comment = `Build configuration list for PBXNativeTarget "${EXTENSION_NAME}"`;
    return { uuid: existing[0], target };
  }

  const uuid = project.generateUuid();
  const target = {
    isa: 'PBXNativeTarget',
    buildConfigurationList,
    buildPhases: [],
    buildRules: [],
    dependencies: [],
    name: EXTENSION_NAME,
    productName: EXTENSION_NAME,
    productReference,
    productType: '"com.apple.product-type.app-extension"',
  };
  addCommented(nativeTargets, uuid, target, EXTENSION_NAME);

  const projectObject = getProjectObject(project);
  if (projectObject && !projectObject.targets?.some((item) => item.value === uuid)) {
    projectObject.targets = projectObject.targets || [];
    projectObject.targets.push({ value: uuid, comment: EXTENSION_NAME });
  }

  return { uuid, target };
}

function ensureTargetDependency(project, appTarget, extensionTarget) {
  if (appTarget.target.dependencies?.some((dependency) => dependency.comment === EXTENSION_NAME)) return;

  const containerProxies = section(project, 'PBXContainerItemProxy');
  const targetDependencies = section(project, 'PBXTargetDependency');
  const projectObject = getProjectObject(project);
  const proxyUuid = project.generateUuid();
  addCommented(
    containerProxies,
    proxyUuid,
    {
      isa: 'PBXContainerItemProxy',
      containerPortal: project.getFirstProject().uuid,
      proxyType: 1,
      remoteGlobalIDString: extensionTarget.uuid,
      remoteInfo: EXTENSION_NAME,
    },
    `PBXContainerItemProxy`,
  );

  const dependencyUuid = project.generateUuid();
  addCommented(
    targetDependencies,
    dependencyUuid,
    {
      isa: 'PBXTargetDependency',
      target: extensionTarget.uuid,
      targetProxy: proxyUuid,
    },
    EXTENSION_NAME,
  );

  appTarget.target.dependencies = appTarget.target.dependencies || [];
  appTarget.target.dependencies.push({ value: dependencyUuid, comment: EXTENSION_NAME });
}

function ensureExtensionWiring(project) {
  ensureGroup(project);
  const extensionTarget = ensureTarget(project);
  // xcode lib returns { uuid, firstTarget } — normalize to the { uuid, target }
  // shape the wiring helpers expect (SDK 57 upgrade).
  const firstTarget = project.getFirstTarget();
  const appTarget = { uuid: firstTarget.uuid, target: firstTarget.firstTarget || firstTarget.target };
  if (!appTarget) return;
  const ownedUuidsOf = (target) => {
    const owned = new Set();
    for (const phaseRef of target.buildPhases || []) {
      for (const phaseType of ['PBXSourcesBuildPhase', 'PBXFrameworksBuildPhase', 'PBXResourcesBuildPhase', 'PBXCopyFilesBuildPhase']) {
        const phase = section(project, phaseType)[phaseRef.value];
        if (phase) for (const f of phase.files || []) owned.add(f.value);
      }
    }
    return owned;
  };
  const owned = ownedUuidsOf(extensionTarget.target);
  const appOwned = ownedUuidsOf(appTarget.target);

  const sourceBuildFiles = SOURCE_FILES.map((file) => {
    const fileRef = ensureFileReference(project, {
      path: `../targets/file-provider/${file}`,
      name: file,
      fileType: 'sourcecode.swift',
    });
    return {
      value: ensureBuildFile(project, fileRef, `${file} in Sources`, undefined, owned),
      comment: `${file} in Sources`,
    };
  });

  for (const file of CRYPTO_SHARED_FILES) {
    const fileRef = ensureFileReference(project, {
      path: file.path,
      name: file.name,
      fileType: 'sourcecode.swift',
    });
    sourceBuildFiles.push({
      value: ensureBuildFile(project, fileRef, `${file.name} in Sources`, undefined, owned),
      comment: `${file.name} in Sources`,
    });
  }

  const uniffiRef = ensureFileReference(project, {
    path: 'Beebeeb/beebeeb_uniffi.swift',
    name: 'beebeeb_uniffi.swift',
    fileType: 'sourcecode.swift',
  });
  sourceBuildFiles.push({
    value: ensureBuildFile(project, uniffiRef, 'beebeeb_uniffi.swift in Sources', undefined, owned),
    comment: 'beebeeb_uniffi.swift in Sources',
  });

  const frameworkRef =
    findObject(section(project, 'PBXFileReference'), (value) => value.path === 'BeebeebCore.xcframework')?.[0] ||
    ensureFileReference(project, {
      path: 'BeebeebCore.xcframework',
      name: 'BeebeebCore.xcframework',
      fileType: 'wrapper.xcframework',
    });
  const frameworkBuildFile = {
    value: ensureBuildFile(project, frameworkRef, 'BeebeebCore.xcframework in Frameworks', undefined, owned),
    comment: 'BeebeebCore.xcframework in Frameworks',
  };

  ensureBuildPhase(project, extensionTarget.target, 'PBXSourcesBuildPhase', 'Sources', sourceBuildFiles);
  ensureBuildPhase(project, extensionTarget.target, 'PBXFrameworksBuildPhase', 'Frameworks', [frameworkBuildFile]);
  ensureBuildPhase(project, extensionTarget.target, 'PBXResourcesBuildPhase', 'Resources', []);

  const productBuildFile = {
    value: ensureBuildFile(project, extensionTarget.target.productReference, `${EXTENSION_NAME}.appex in Embed App Extensions`, {
      ATTRIBUTES: ['RemoveHeadersOnCopy'],
    }, appOwned),
    comment: `${EXTENSION_NAME}.appex in Embed App Extensions`,
  };
  const embedPhaseUuid = ensureBuildPhase(
    project,
    appTarget.target,
    'PBXCopyFilesBuildPhase',
    'Embed App Extensions',
    [productBuildFile],
  );
  const embedPhase = section(project, 'PBXCopyFilesBuildPhase')[embedPhaseUuid];
  embedPhase.dstPath = '""';
  embedPhase.dstSubfolderSpec = 13;
  embedPhase.name = '"Embed App Extensions"';

  ensureTargetDependency(project, appTarget, extensionTarget);
}

function withFileProvider(config) {
  // Step 1: Add extension entitlements
  config = withEntitlementsPlist(config, (config) => {
    config.modResults['com.apple.security.application-groups'] = unique([
      ...(config.modResults['com.apple.security.application-groups'] || []),
      APP_GROUP,
    ]);
    config.modResults['keychain-access-groups'] = unique([
      ...(config.modResults['keychain-access-groups'] || []),
      ...APP_KEYCHAIN_ACCESS_GROUPS,
    ]);
    return config;
  });

  // Step 2: Add NSExtension key to Info.plist for the main app
  config = withInfoPlist(config, (config) => {
    config.modResults.NSFileProviderPresenceAuthorized = true;
    return config;
  });

  // Step 3: Add the extension target to the Xcode project
  config = withXcodeProject(config, async (config) => {
    const project = config.modResults;
    const iosDir = config.modRequest.platformProjectRoot;
    const extDir = path.join(iosDir, EXTENSION_NAME);

    // Create extension directory
    if (!fs.existsSync(extDir)) {
      fs.mkdirSync(extDir, { recursive: true });
    }

    // Create Info.plist for the extension
    const infoPlist = `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleDevelopmentRegion</key>
  <string>en</string>
  <key>CFBundleDisplayName</key>
  <string>Beebeeb</string>
  <key>CFBundleExecutable</key>
  <string>$(EXECUTABLE_NAME)</string>
  <key>CFBundleIdentifier</key>
  <string>$(PRODUCT_BUNDLE_IDENTIFIER)</string>
  <key>CFBundleInfoDictionaryVersion</key>
  <string>6.0</string>
  <key>CFBundleName</key>
  <string>$(PRODUCT_NAME)</string>
  <key>CFBundlePackageType</key>
  <string>XPC!</string>
  <key>CFBundleShortVersionString</key>
  <string>$(MARKETING_VERSION)</string>
  <key>CFBundleVersion</key>
  <string>$(CURRENT_PROJECT_VERSION)</string>
  <key>NSExtension</key>
  <dict>
    <key>NSExtensionFileProviderDocumentGroup</key>
    <string>${APP_GROUP}</string>
    <key>NSExtensionFileProviderSupportsEnumeration</key>
    <true/>
    <key>NSExtensionPointIdentifier</key>
    <string>com.apple.fileprovider-nonui</string>
    <key>NSExtensionPrincipalClass</key>
    <string>$(PRODUCT_MODULE_NAME).FileProviderExtension</string>
  </dict>
</dict>
</plist>`;
    fs.writeFileSync(path.join(extDir, 'Info.plist'), infoPlist);

    // Create entitlements for the extension
    fs.writeFileSync(path.join(extDir, `${EXTENSION_NAME}.entitlements`), extensionEntitlementsPlist());

    normalizeUniffiGroup(project);
    ensureExtensionWiring(project);
    normalizeUniffiGroup(project);
    console.log(`[FileProvider] Wired '${EXTENSION_NAME}' target and refreshed ${extDir}`);

    return config;
  });

  return config;
}

// Task 1594 round 5: exported (as a property on the plugin function, which
// does not change how Expo consumes the default export) so
// `src/lib/file-provider-plugin-sources.test.ts` can diff this list against
// the real files in targets/file-provider/ without re-implementing it.
withFileProvider.SOURCE_FILES = SOURCE_FILES;
// Task 1722 round 4: exported for src/lib/file-provider-key-access-group.test.ts,
// which checks the committed ios/ entitlements against what prebuild writes.
withFileProvider.APP_KEYCHAIN_ACCESS_GROUPS = APP_KEYCHAIN_ACCESS_GROUPS;
withFileProvider.extensionEntitlementsPlist = extensionEntitlementsPlist;

module.exports = withFileProvider;
