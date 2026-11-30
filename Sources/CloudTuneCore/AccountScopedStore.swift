import Foundation

package struct AccountPaths: Equatable, Sendable {
    package let accountId: String
    package let bucketHash: String
    package let accountDir: URL
    package let cacheDir: URL
    package let stagingDir: URL
    package let settingsURL: URL
    package let libraryURL: URL
    package let cacheIndexURL: URL
    package let transfersURL: URL
    package let exportBookmarkURL: URL

    package init(baseRoot: URL, accountId: String) {
        let hash = Cloud189Protocol.accountBucketHash(for: accountId)
        let dir = baseRoot.appendingPathComponent("accounts/\(hash)", isDirectory: true)
        self.accountId = accountId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        self.bucketHash = hash
        self.accountDir = dir
        self.cacheDir = dir.appendingPathComponent("cache", isDirectory: true)
        self.stagingDir = dir.appendingPathComponent("staging", isDirectory: true)
        self.settingsURL = dir.appendingPathComponent("settings.json")
        self.libraryURL = dir.appendingPathComponent("library.json")
        self.cacheIndexURL = self.cacheDir.appendingPathComponent("index.json")
        self.transfersURL = dir.appendingPathComponent("transfers.json")
        self.exportBookmarkURL = dir.appendingPathComponent("export-bookmark.bin")
    }
}

private final class ExportCancellationToken: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false

    var isCancelled: Bool {
        lock.withLock { cancelled }
    }

    func cancel() {
        lock.withLock { cancelled = true }
    }
}

package actor AccountScopedStore {
    package let rootDirectory: URL
    private let fm = FileManager.default
    private var settingsMutationSequence: UInt64 = 0

    package init(rootDirectory: URL? = nil) throws {
        if let rootDirectory {
            self.rootDirectory = rootDirectory
        } else {
            let appSupport = try FileManager.default.url(
                for: .applicationSupportDirectory,
                in: .userDomainMask,
                appropriateFor: nil,
                create: true
            )
            self.rootDirectory = appSupport.appendingPathComponent("com.gosu.cloudtune", isDirectory: true)
        }
        try fm.createDirectory(at: self.rootDirectory, withIntermediateDirectories: true)
    }

    private init(uncheckedDirectory: URL) {
        self.rootDirectory = uncheckedDirectory
        do {
            try fm.createDirectory(at: uncheckedDirectory, withIntermediateDirectories: true)
        } catch {
            // Directory creation error will surface on subsequent read/write calls
        }
    }

    package static func resolveOrFallback(_ explicit: AccountScopedStore?) -> (store: AccountScopedStore, warning: String?) {
        if let explicit {
            return (explicit, nil)
        }
        do {
            return (try AccountScopedStore(), nil)
        } catch {
            let fallbackURL = FileManager.default.temporaryDirectory
                .appendingPathComponent("com.gosu.cloudtune.fallback", isDirectory: true)
            return (
                AccountScopedStore(uncheckedDirectory: fallbackURL),
                "应用支持目录不可用，已回退临时存储：\(error.localizedDescription)"
            )
        }
    }

    package func paths(for accountId: String) throws -> AccountPaths {
        let resolved = AccountPaths(baseRoot: rootDirectory, accountId: accountId)
        for dir in [resolved.accountDir, resolved.cacheDir, resolved.stagingDir] {
            try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        return resolved
    }

    package func loadSettingsIfPresent(for accountId: String) throws -> AccountSettings? {
        let p = try paths(for: accountId)
        guard fm.fileExists(atPath: p.settingsURL.path),
              let data = try? Data(contentsOf: p.settingsURL) else {
            return nil
        }
        return try? JSONDecoder().decode(AccountSettings.self, from: data)
    }

    package func saveSettings(_ settings: AccountSettings, for accountId: String) throws {
        let p = try paths(for: accountId)
        let data = try JSONEncoder().encode(settings)
        try data.write(to: p.settingsURL, options: .atomic)
    }

    @discardableResult
    package func mutateSettings(
        for accountId: String,
        base: AccountSettings = AccountSettings(),
        _ transform: @Sendable (inout AccountSettings) -> Void
    ) throws -> (settings: AccountSettings, sequence: UInt64) {
        var settings = (try loadSettingsIfPresent(for: accountId)) ?? base
        transform(&settings)
        try saveSettings(settings, for: accountId)
        settingsMutationSequence &+= 1
        return (settings, settingsMutationSequence)
    }

    package func loadLibrary(for accountId: String) throws -> [TrackSummary] {
        let p = try paths(for: accountId)
        guard let data = try? Data(contentsOf: p.libraryURL) else {
            return []
        }
        if let decoded = try? JSONDecoder().decode([TrackSummary].self, from: data),
           decoded.allSatisfy({ !$0.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !$0.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }) {
            return decoded
        }
        guard let rawArray = try? JSONSerialization.jsonObject(with: data) as? [Any] else {
            return []
        }
        let decoder = JSONDecoder()
        var recovered: [TrackSummary] = []
        recovered.reserveCapacity(rawArray.count)
        for element in rawArray {
            guard JSONSerialization.isValidJSONObject(element),
                  let dict = element as? [String: Any],
                  let itemData = try? JSONSerialization.data(withJSONObject: dict),
                  let track = try? decoder.decode(TrackSummary.self, from: itemData),
                  !track.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  !track.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                continue
            }
            recovered.append(track)
        }
        return recovered
    }

    package func saveLibrary(_ tracks: [TrackSummary], for accountId: String) throws {
        let p = try paths(for: accountId)
        let data = try JSONEncoder().encode(tracks)
        try data.write(to: p.libraryURL, options: .atomic)
    }

    @discardableResult
    package func saveExportDirectoryBookmarkAndSettings(
        _ folderURL: URL,
        baseSettings: AccountSettings? = nil,
        for accountId: String
    ) throws -> (displayName: String, settings: AccountSettings, sequence: UInt64) {
        let p = try paths(for: accountId)
        let didStart = folderURL.startAccessingSecurityScopedResource()
        defer {
            if didStart { folderURL.stopAccessingSecurityScopedResource() }
        }
        #if os(macOS)
        let options: URL.BookmarkCreationOptions = [.withSecurityScope]
        #else
        // On iOS, standard bookmarks created while accessing a security-scoped resource
        // implicitly embed security scope, whereas `.minimalBookmark` strips security scope.
        let options: URL.BookmarkCreationOptions = []
        #endif
        let bookmarkData = try folderURL.bookmarkData(
            options: options,
            includingResourceValuesForKeys: nil,
            relativeTo: nil
        )
        try bookmarkData.write(to: p.exportBookmarkURL, options: .atomic)
        let displayName = folderURL.lastPathComponent
        let mutated = try mutateSettings(for: accountId, base: baseSettings ?? AccountSettings()) { settings in
            settings.exportFolderDisplayName = displayName
        }
        return (displayName, mutated.settings, mutated.sequence)
    }

    package func captureExportBookmarkData(
        explicitDirectoryURL: URL? = nil,
        for accountId: String
    ) -> Data? {
        if let explicitDirectoryURL {
            let didStart = explicitDirectoryURL.startAccessingSecurityScopedResource()
            defer {
                if didStart { explicitDirectoryURL.stopAccessingSecurityScopedResource() }
            }
            #if os(macOS)
            let options: URL.BookmarkCreationOptions = [.withSecurityScope]
            #else
            let options: URL.BookmarkCreationOptions = []
            #endif
            if let data = try? explicitDirectoryURL.bookmarkData(
                options: options,
                includingResourceValuesForKeys: nil,
                relativeTo: nil
            ) {
                return data
            }
        }
        guard let p = try? paths(for: accountId) else {
            return nil
        }
        return try? Data(contentsOf: p.exportBookmarkURL)
    }

    /// Exports ordered staged part files (or moves a single ephemeral staged file on same-volume exports)
    /// into the user-selected folder using security-scoped bookmark + off-actor `NSFileCoordinator`.
    package func exportStagedParts(
        partURLs: [URL],
        expectedTotalBytes: UInt64? = nil,
        relativeSubpath: String,
        explicitDirectoryURL: URL? = nil,
        manifestBookmarkData: Data? = nil,
        consumeSingleStagedFile: Bool = false,
        for accountId: String
    ) async throws -> URL {
        guard !partURLs.isEmpty else {
            throw CloudTuneError.invalidRequest("导出分片列表为空")
        }
        let folderURL = try resolveExportDirectoryURL(
            explicitDirectoryURL: explicitDirectoryURL,
            manifestBookmarkData: manifestBookmarkData,
            for: accountId
        )
        return try await Self.coordinateAndStreamPartsOffActor(
            partURLs: partURLs,
            expectedTotalBytes: expectedTotalBytes,
            relativeSubpath: relativeSubpath,
            folderURL: folderURL,
            consumeSingleStagedFile: consumeSingleStagedFile
        )
    }

    private func resolveExportDirectoryURL(
        explicitDirectoryURL: URL?,
        manifestBookmarkData: Data?,
        for accountId: String
    ) throws -> URL {
        if let explicitDirectoryURL {
            return explicitDirectoryURL
        }
        let p = try paths(for: accountId)
        let bookmarkData: Data
        let usedAccountDefaultBookmark: Bool
        if let manifestBookmarkData {
            bookmarkData = manifestBookmarkData
            usedAccountDefaultBookmark = false
        } else if let defaultBookmarkData = try? Data(contentsOf: p.exportBookmarkURL) {
            bookmarkData = defaultBookmarkData
            usedAccountDefaultBookmark = true
        } else {
            throw CloudTuneError.exportPermissionRevoked("尚未选择导出目录或目录授权已失效，请重新选择导出文件夹。")
        }
        var isStale = false
        #if os(macOS)
        let resolveOptions: URL.BookmarkResolutionOptions = [.withSecurityScope]
        #else
        let resolveOptions: URL.BookmarkResolutionOptions = []
        #endif
        guard let resolved = try? URL(
            resolvingBookmarkData: bookmarkData,
            options: resolveOptions,
            relativeTo: nil,
            bookmarkDataIsStale: &isStale
        ) else {
            throw CloudTuneError.exportPermissionRevoked("导出文件夹权限已撤销，请重新授权下载目录。")
        }
        if isStale && usedAccountDefaultBookmark {
            let refreshedAccess = resolved.startAccessingSecurityScopedResource()
            defer {
                if refreshedAccess { resolved.stopAccessingSecurityScopedResource() }
            }
            #if os(macOS)
            let refreshCreationOptions: URL.BookmarkCreationOptions = [.withSecurityScope]
            #else
            let refreshCreationOptions: URL.BookmarkCreationOptions = []
            #endif
            if let refreshedData = try? resolved.bookmarkData(
                options: refreshCreationOptions,
                includingResourceValuesForKeys: nil,
                relativeTo: nil
            ) {
                try? refreshedData.write(to: p.exportBookmarkURL, options: .atomic)
            }
        }
        return resolved
    }

    nonisolated private static func coordinateAndStreamPartsOffActor(
        partURLs: [URL],
        expectedTotalBytes: UInt64?,
        relativeSubpath: String,
        folderURL: URL,
        consumeSingleStagedFile: Bool
    ) async throws -> URL {
        try Task.checkCancellation()
        let token = ExportCancellationToken()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                DispatchQueue.global(qos: .userInitiated).async {
                    do {
                        let result = try performCoordinatedPartExport(
                            partURLs: partURLs,
                            expectedTotalBytes: expectedTotalBytes,
                            relativeSubpath: relativeSubpath,
                            folderURL: folderURL,
                            consumeSingleStagedFile: consumeSingleStagedFile,
                            cancellationToken: token
                        )
                        continuation.resume(returning: result)
                    } catch {
                        continuation.resume(throwing: error)
                    }
                }
            }
        } onCancel: {
            token.cancel()
        }
    }

    nonisolated private static func performCoordinatedPartExport(
        partURLs: [URL],
        expectedTotalBytes: UInt64?,
        relativeSubpath: String,
        folderURL: URL,
        consumeSingleStagedFile: Bool,
        cancellationToken: ExportCancellationToken
    ) throws -> URL {
        if cancellationToken.isCancelled {
            throw CancellationError()
        }
        let didStart = folderURL.startAccessingSecurityScopedResource()
        defer {
            if didStart { folderURL.stopAccessingSecurityScopedResource() }
        }

        let components = relativeSubpath
            .split(separator: "/")
            .map { Cloud189Protocol.sanitizeFileName(String($0)) }
            .filter { !$0.isEmpty && $0 != "." && $0 != ".." }
        guard !components.isEmpty else {
            throw CloudTuneError.invalidRequest("导出文件名为空")
        }

        let baseDirectoryURL = ((folderURL as NSURL).filePathURL ?? folderURL).standardizedFileURL
        let canonicalBasePath = baseDirectoryURL.resolvingSymlinksInPath().standardizedFileURL.path
        let basePrefix = canonicalBasePath.hasSuffix("/") ? canonicalBasePath : (canonicalBasePath + "/")
        var targetURL = baseDirectoryURL
        for part in components.dropLast() {
            targetURL.appendPathComponent(part, isDirectory: true)
            if let vals = try? targetURL.resourceValues(forKeys: [.isSymbolicLinkKey, .isDirectoryKey]) {
                if vals.isSymbolicLink == true {
                    throw CloudTuneError.storageError("拒绝穿过符号链接目录导出：\(part)")
                }
                if vals.isDirectory == false {
                    throw CloudTuneError.storageError("导出路径已存在同名文件：\(part)")
                }
            }
        }
        let parentDir = targetURL
        targetURL.appendPathComponent(components.last!, isDirectory: false)
        let canonicalParentPath = parentDir.resolvingSymlinksInPath().standardizedFileURL.path
        let canonicalTargetPath = URL(fileURLWithPath: canonicalParentPath, isDirectory: true)
            .appendingPathComponent(components.last!, isDirectory: false)
            .standardizedFileURL
            .path
        guard canonicalTargetPath.hasPrefix(basePrefix) else {
            throw CloudTuneError.invalidRequest("导出路径越界")
        }

        var coordinatorError: NSError?
        var writeError: Error?
        let targetLeafName = components.last!
        let coordinator = NSFileCoordinator()
        coordinator.coordinate(writingItemAt: targetURL, options: .forReplacing, error: &coordinatorError) { coordinatedURL in
            do {
                if cancellationToken.isCancelled {
                    throw CancellationError()
                }
                let fm = FileManager.default
                try fm.createDirectory(at: parentDir, withIntermediateDirectories: true)
                if let linkVals = try? coordinatedURL.resourceValues(forKeys: [.isSymbolicLinkKey]),
                   linkVals.isSymbolicLink == true {
                    throw CloudTuneError.storageError("导出目标路径不允许覆盖符号链接：\(targetLeafName)")
                }
                var isDir: ObjCBool = false
                if fm.fileExists(atPath: coordinatedURL.path, isDirectory: &isDir), isDir.boolValue {
                    throw CloudTuneError.storageError("导出目标路径已存在同名文件夹：\(targetLeafName)")
                }
                let tempName = ".cloudtune-export-\(UUID().uuidString.lowercased()).tmp"
                let tempURL = coordinatedURL.deletingLastPathComponent().appendingPathComponent(tempName, isDirectory: false)
                let singleStagedURL: URL? = (consumeSingleStagedFile && partURLs.count == 1) ? partURLs[0] : nil
                var linkedSingleFileDirectly = false
                var movedSingleFileDirectly = false
                var exportedSuccessfully = false
                defer {
                    if movedSingleFileDirectly && !exportedSuccessfully, let singleStagedURL {
                        if fm.fileExists(atPath: tempURL.path) && !fm.fileExists(atPath: singleStagedURL.path) {
                            try? fm.moveItem(at: tempURL, to: singleStagedURL)
                        }
                    }
                    if movedSingleFileDirectly && !exportedSuccessfully,
                       let singleStagedURL,
                       !fm.fileExists(atPath: singleStagedURL.path) {
                        // Preserve tempURL if rollback to singleStagedURL failed so staged bytes are not destroyed.
                    } else {
                        try? fm.removeItem(at: tempURL)
                    }
                }

                if let singleURL = singleStagedURL {
                    if let attrs = try? fm.attributesOfItem(atPath: singleURL.path),
                       let rawSize = attrs[.size] as? NSNumber {
                        let diskSize = rawSize.uint64Value
                        if expectedTotalBytes == nil || expectedTotalBytes == 0 || diskSize == expectedTotalBytes {
                            if (try? fm.linkItem(at: singleURL, to: tempURL)) != nil {
                                linkedSingleFileDirectly = true
                            } else {
                                let srcVol = (try? singleURL.resourceValues(forKeys: [.volumeIdentifierKey]))?.volumeIdentifier as? NSObject
                                let dstVol = (try? parentDir.resourceValues(forKeys: [.volumeIdentifierKey]))?.volumeIdentifier as? NSObject
                                if let srcVol, let dstVol, srcVol.isEqual(dstVol),
                                   (try? fm.moveItem(at: singleURL, to: tempURL)) != nil {
                                    movedSingleFileDirectly = true
                                }
                            }
                        }
                    }
                }

                if !linkedSingleFileDirectly && !movedSingleFileDirectly {
                    guard fm.createFile(atPath: tempURL.path, contents: nil) else {
                        throw CloudTuneError.exportPermissionRevoked("无法在导出目录中创建临时文件")
                    }
                    let outHandle = try FileHandle(forWritingTo: tempURL)
                    var totalWritten: UInt64 = 0
                    do {
                        for partURL in partURLs {
                            if cancellationToken.isCancelled {
                                throw CancellationError()
                            }
                            let inHandle = try FileHandle(forReadingFrom: partURL)
                            defer { try? inHandle.close() }
                            while let chunk = try inHandle.read(upToCount: 131_072), !chunk.isEmpty {
                                if cancellationToken.isCancelled {
                                    throw CancellationError()
                                }
                                try outHandle.write(contentsOf: chunk)
                                totalWritten += UInt64(chunk.count)
                            }
                        }
                        try outHandle.close()
                    } catch {
                        try? outHandle.close()
                        throw error
                    }

                    if cancellationToken.isCancelled {
                        throw CancellationError()
                    }

                    if let expectedTotalBytes, expectedTotalBytes > 0, totalWritten != expectedTotalBytes {
                        throw CloudTuneError.storageError(
                            "导出分片大小校验失败：实际写入 \(totalWritten) 字节，预期 \(expectedTotalBytes) 字节"
                        )
                    }
                } else if cancellationToken.isCancelled {
                    throw CancellationError()
                }

                var replaceIsDir: ObjCBool = false
                if fm.fileExists(atPath: coordinatedURL.path, isDirectory: &replaceIsDir) {
                    if replaceIsDir.boolValue {
                        throw CloudTuneError.storageError("导出目标路径已存在同名文件夹：\(targetLeafName)")
                    }
                    _ = try fm.replaceItemAt(coordinatedURL, withItemAt: tempURL)
                } else {
                    try fm.moveItem(at: tempURL, to: coordinatedURL)
                }
                exportedSuccessfully = true
                if !movedSingleFileDirectly, let singleStagedURL {
                    try? fm.removeItem(at: singleStagedURL)
                }
            } catch {
                writeError = error
            }
        }
        if let writeError {
            if writeError is CancellationError {
                throw CancellationError()
            }
            if let ctError = writeError as? CloudTuneError {
                throw ctError
            }
            throw CloudTuneError.exportPermissionRevoked("导出文件失败: \(writeError.localizedDescription)")
        }
        if let coordinatorError {
            throw CloudTuneError.exportPermissionRevoked("写入导出目录被拒绝: \(coordinatorError.localizedDescription)")
        }
        return targetURL
    }

    /// Non-destructive migration from legacy Tauri directories (`com.gosu.cloudtune` flat root,
    /// `/Applications/CloudTune.app/Contents/MacOS/data`, and `com.cloudtune.desktop`) if present.
    package func migrateLegacyTauriDataIfPresent(
        legacyRoot: URL? = nil,
        candidateRoots: [URL]? = nil
    ) -> PersistedRefreshCredential? {
        let marker = rootDirectory.appendingPathComponent(".migrated-v2")
        guard !fm.fileExists(atPath: marker.path) else { return nil }

        let rawCandidates: [URL]
        if let candidateRoots {
            rawCandidates = candidateRoots
        } else if let legacyRoot {
            rawCandidates = [legacyRoot]
        } else {
            var defaults: [URL] = [rootDirectory]
            #if os(macOS)
            defaults.append(URL(fileURLWithPath: "/Applications/CloudTune.app/Contents/MacOS/data", isDirectory: true))
            if let appSupport = try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: false) {
                defaults.append(appSupport.appendingPathComponent("com.cloudtune.desktop", isDirectory: true))
            }
            #endif
            rawCandidates = defaults
        }

        var seenPaths = Set<String>()
        var matchedCandidate: URL?
        var parsedSettings: [String: Any]?
        var bestScore = -1
        for dir in rawCandidates {
            let stdPath = dir.standardizedFileURL.path
            guard seenPaths.insert(stdPath).inserted else { continue }
            let settingsURL = dir.appendingPathComponent("settings.json")
            guard let settingsData = try? Data(contentsOf: settingsURL),
                  let json = try? JSONSerialization.jsonObject(with: settingsData) as? [String: Any] else {
                continue
            }
            let hasToken = (Cloud189Protocol.stringValue(json["refreshToken"]) != nil)
            let hasAccount = (Cloud189Protocol.stringValue(json["accountName"]) != nil)
            let hasFolder = (Cloud189Protocol.stringValue(json["musicFolderId"]) != nil)
            let hasLibrary = fm.fileExists(atPath: dir.appendingPathComponent("library.json").path)
            let score = (hasToken ? 8 : 0) + (hasAccount ? 4 : 0) + (hasFolder ? 2 : 0) + (hasLibrary ? 1 : 0)
            if score > bestScore {
                bestScore = score
                matchedCandidate = dir
                parsedSettings = json
                if hasToken { break }
            }
        }

        guard let candidate = matchedCandidate, let json = parsedSettings else {
            try? Data("none".utf8).write(to: marker, options: .atomic)
            return nil
        }

        let accountName = Cloud189Protocol.stringValue(json["accountName"])
        let refreshToken = Cloud189Protocol.stringValue(json["refreshToken"]) ?? ""
        let targetAccount: String
        if let accountName, accountName != Cloud189Constants.defaultAccountDisplayName {
            targetAccount = accountName
        } else if !refreshToken.isEmpty {
            targetAccount = Cloud189Protocol.deriveFallbackAccountKey(
                refreshToken: refreshToken,
                accessToken: nil,
                sessionKey: "legacy_account"
            )
        } else {
            targetAccount = "legacy_account"
        }

        if let p = try? paths(for: targetAccount) {
            if !fm.fileExists(atPath: p.settingsURL.path) {
                var migrated = AccountSettings()
                if let fid = Cloud189Protocol.stringValue(json["musicFolderId"]),
                   let fname = Cloud189Protocol.stringValue(json["musicFolderName"]) {
                    migrated.musicFolder = FolderSelection(id: fid, name: fname)
                }
                if let limit = Cloud189Protocol.intValue(json["cacheLimitMb"]), limit >= Int(AccountSettings.minCacheLimitMB) {
                    migrated.cacheLimitMb = UInt64(limit)
                }
                if let dlThreads = Cloud189Protocol.intValue(json["downloadThreads"]) {
                    migrated.downloadThreads = min(max(1, dlThreads), AccountSettings.maxDownloadThreads)
                }
                if let cThreads = Cloud189Protocol.intValue(json["cacheThreads"]) {
                    migrated.cacheThreads = min(max(1, cThreads), AccountSettings.maxCacheThreads)
                }
                if let modeRaw = Cloud189Protocol.stringValue(json["playbackMode"]),
                   let mode = PlaybackMode(rawValue: modeRaw) {
                    migrated.playbackMode = mode
                }
                if let appRaw = Cloud189Protocol.stringValue(json["appearanceMode"]),
                   let appMode = AppearanceMode(rawValue: appRaw.lowercased()) {
                    migrated.appearanceMode = appMode
                }
                try? saveSettings(migrated, for: targetAccount)
            }
            let legacyLib = candidate.appendingPathComponent("library.json")
            if fm.fileExists(atPath: legacyLib.path), !fm.fileExists(atPath: p.libraryURL.path) {
                try? fm.copyItem(at: legacyLib, to: p.libraryURL)
            }
        }

        try? Data("ok".utf8).write(to: marker, options: .atomic)
        return PersistedRefreshCredential(
            refreshToken: refreshToken,
            accountName: accountName,
            accountKey: targetAccount
        )
    }
}
