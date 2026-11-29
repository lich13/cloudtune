import Darwin
import Foundation
import Security

package enum KeychainLoadResult: Equatable, Sendable {
    case found(PersistedRefreshCredential)
    case notFound
    case deferredBySystem(Int32)
    case deniedOrFailed(Int32)

    package static let cssmErrCSPInDarkWake: Int32 = -2_147_415_834
    package static let errSecInteractionNotAllowedCode: Int32 = -25_308
    package static let errSecInteractionRequiredCode: Int32 = -25_315
    package static let errSecItemNotFoundCode: Int32 = -25_300

    package static func classify(status: Int32, data: Data?) -> KeychainLoadResult {
        if status == errSecSuccess {
            guard let data,
                  let cred = try? JSONDecoder().decode(PersistedRefreshCredential.self, from: data) else {
                return .notFound
            }
            return .found(cred)
        }
        if status == errSecItemNotFoundCode {
            return .notFound
        }
        switch status {
        case cssmErrCSPInDarkWake, errSecInteractionNotAllowedCode, errSecInteractionRequiredCode:
            return .deferredBySystem(status)
        default:
            return .deniedOrFailed(status)
        }
    }
}

package enum CredentialIssue: Equatable, Sendable {
    case deferredBySystem(status: Int32)
    case deniedOrFailed(status: Int32)

    package var userMessage: String {
        switch self {
        case let .deferredBySystem(code):
            return "系统正在唤醒或锁屏，钥匙串凭据读取已暂缓 (status=\(code))，未清除您的登录记录。"
        case let .deniedOrFailed(code):
            return "钥匙串凭据访问未获授权或签名变更 (status=\(code))，可点击重试授权或重新登录覆盖。"
        }
    }
}

package protocol KeychainBackend: Sendable {
    func readCredential() -> KeychainLoadResult
    func saveCredential(_ credential: PersistedRefreshCredential) throws
    func deleteCredential()
    func deleteCredentialVerified() throws
    func hasStoredCredential() -> Bool
}

package extension KeychainBackend {
    func deleteCredentialVerified() throws {
        deleteCredential()
    }

    func hasStoredCredential() -> Bool {
        if case .found = readCredential() {
            return true
        }
        return false
    }
}

/// Pure state machine governing Keychain access classification, DarkWake deferral protection,
/// retry cooldowns, and ensuring transient ACL/DarkWake errors never trigger false logouts.
package struct CredentialStateMachine: Sendable {
    package static let retryCooldownSec: TimeInterval = 3.0

    package private(set) var cachedCredential: PersistedRefreshCredential?
    package private(set) var activeIssue: CredentialIssue?
    package private(set) var isKnownMissing: Bool = false
    private var lastAttemptAt: Date?

    package init() {}

    package mutating func load(
        isInteractiveGUI: Bool,
        userInitiatedRetry: Bool = false,
        now: Date = Date(),
        backend: KeychainBackend
    ) -> (credential: PersistedRefreshCredential?, issue: CredentialIssue?) {
        if userInitiatedRetry {
            activeIssue = nil
            isKnownMissing = false
            lastAttemptAt = nil
        } else {
            if let cachedCredential {
                return (cachedCredential, nil)
            }
            if case .deniedOrFailed = activeIssue {
                return (nil, activeIssue)
            }
            if case .deferredBySystem = activeIssue {
                guard isInteractiveGUI else {
                    return (nil, activeIssue)
                }
                if let last = lastAttemptAt, now.timeIntervalSince(last) < Self.retryCooldownSec {
                    return (nil, activeIssue)
                }
            }
            if isKnownMissing {
                return (nil, nil)
            }
        }

        lastAttemptAt = now
        switch backend.readCredential() {
        case let .found(cred):
            cachedCredential = cred
            activeIssue = nil
            isKnownMissing = false
            return (cred, nil)
        case .notFound:
            cachedCredential = nil
            activeIssue = nil
            isKnownMissing = true
            return (nil, nil)
        case let .deferredBySystem(code):
            cachedCredential = nil
            activeIssue = .deferredBySystem(status: code)
            isKnownMissing = false
            return (nil, activeIssue)
        case let .deniedOrFailed(code):
            cachedCredential = nil
            activeIssue = .deniedOrFailed(status: code)
            isKnownMissing = false
            return (nil, activeIssue)
        }
    }

    package mutating func save(_ credential: PersistedRefreshCredential, backend: KeychainBackend) throws {
        try backend.saveCredential(credential)
        cachedCredential = credential
        activeIssue = nil
        isKnownMissing = false
    }

    package mutating func clear(backend: KeychainBackend) {
        backend.deleteCredential()
        cachedCredential = nil
        activeIssue = nil
        isKnownMissing = true
    }

    package mutating func clearVerified(backend: KeychainBackend) throws {
        try backend.deleteCredentialVerified()
        cachedCredential = nil
        activeIssue = nil
        isKnownMissing = true
    }

    package func hasPersistedCredential(backend: KeychainBackend) -> Bool {
        if cachedCredential != nil {
            return true
        }
        if isKnownMissing {
            return false
        }
        return backend.hasStoredCredential()
    }
}

package struct SystemKeychainBackend: KeychainBackend {
    package let service: String
    package let account: String

    package init(service: String = "com.gosu.cloudtune.session", account: String = "primary") {
        self.service = service
        self.account = account
    }

    package func readCredential() -> KeychainLoadResult {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        return KeychainLoadResult.classify(status: status, data: item as? Data)
    }

    package func saveCredential(_ credential: PersistedRefreshCredential) throws {
        let data = try JSONEncoder().encode(credential)
        let baseQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]

        let updateStatus = SecItemUpdate(baseQuery as CFDictionary, attributes as CFDictionary)
        if updateStatus == errSecSuccess {
            return
        }

        // On ad-hoc cdhash ACL conflict or missing item, delete + add cleanly replaces the entry.
        _ = SecItemDelete(baseQuery as CFDictionary)
        var addQuery = baseQuery
        for (k, v) in attributes {
            addQuery[k] = v
        }
        let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
        guard addStatus == errSecSuccess else {
            throw CloudTuneError.storageError("无法保存登录凭据到钥匙串 (OSStatus \(addStatus))")
        }
    }

    package func deleteCredential() {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        _ = SecItemDelete(query as CFDictionary)
    }

    package func deleteCredentialVerified() throws {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw CloudTuneError.storageError("无法从钥匙串删除登录凭据 (OSStatus \(status))")
        }
    }
}

package struct MacFileCredentialBackend: KeychainBackend, Sendable {
    package let authDirectory: URL

    package var credentialFileURL: URL {
        authDirectory.appendingPathComponent("session-credential.json", isDirectory: false)
    }

    package init(rootDirectory: URL? = nil) {
        if let rootDirectory {
            self.authDirectory = rootDirectory.appendingPathComponent("auth", isDirectory: true)
        } else {
            let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
            self.authDirectory = appSupport
                .appendingPathComponent("com.gosu.cloudtune", isDirectory: true)
                .appendingPathComponent("auth", isDirectory: true)
        }
    }

    package func readCredential() -> KeychainLoadResult {
        let path = credentialFileURL.path
        let fd: Int32 = path.withCString { cPath in
            Darwin.open(cPath, O_RDONLY | O_CLOEXEC)
        }
        if fd < 0 {
            let err = errno
            if err == ENOENT {
                return .notFound
            }
            return .deniedOrFailed(err)
        }
        defer { _ = Darwin.close(fd) }

        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 16_384)
        while true {
            let bytesRead = buffer.withUnsafeMutableBytes { rawBuf -> Int in
                guard let base = rawBuf.baseAddress else { return 0 }
                return Darwin.read(fd, base, rawBuf.count)
            }
            if bytesRead > 0 {
                data.append(buffer, count: bytesRead)
            } else if bytesRead == 0 {
                break
            } else {
                let err = errno
                if err == EINTR {
                    continue
                }
                return .deniedOrFailed(err)
            }
        }

        guard !data.isEmpty,
              let cred = try? JSONDecoder().decode(PersistedRefreshCredential.self, from: data) else {
            return .notFound
        }
        return .found(cred)
    }

    package func saveCredential(_ credential: PersistedRefreshCredential) throws {
        let data: Data
        do {
            data = try JSONEncoder().encode(credential)
        } catch {
            throw CloudTuneError.storageError("无法序列化登录凭据: \(error.localizedDescription)")
        }

        do {
            try FileManager.default.createDirectory(
                at: authDirectory,
                withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700]
            )
        } catch {
            throw CloudTuneError.storageError("无法创建凭据目录: \(error.localizedDescription)")
        }

        let dirPath = authDirectory.path
        let chmodRes = dirPath.withCString { cPath in
            Darwin.chmod(cPath, mode_t(0o700))
        }
        if chmodRes != 0 {
            let err = errno
            throw CloudTuneError.storageError("无法设置凭据目录权限 (errno=\(err))")
        }

        var dirURL = authDirectory
        var backupExcluded = URLResourceValues()
        backupExcluded.isExcludedFromBackup = true
        try? dirURL.setResourceValues(backupExcluded)

        let tempURL = authDirectory.appendingPathComponent(
            ".session-credential-\(UUID().uuidString.lowercased()).tmp",
            isDirectory: false
        )
        let tmpPath = tempURL.path
        let targetPath = credentialFileURL.path

        var fd: Int32 = -1
        do {
            fd = tmpPath.withCString { cTmp in
                Darwin.open(cTmp, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, mode_t(0o600))
            }
            if fd < 0 {
                let err = errno
                throw CloudTuneError.storageError("无法创建登录凭据临时文件 (errno=\(err))")
            }
            if Darwin.fchmod(fd, mode_t(0o600)) != 0 {
                let err = errno
                throw CloudTuneError.storageError("无法设置登录凭据文件权限 (errno=\(err))")
            }

            try data.withUnsafeBytes { rawBuffer in
                guard let base = rawBuffer.baseAddress else { return }
                var offset = 0
                while offset < rawBuffer.count {
                    let written = Darwin.write(fd, base.advanced(by: offset), rawBuffer.count - offset)
                    if written > 0 {
                        offset += written
                    } else if written < 0 && errno == EINTR {
                        continue
                    } else {
                        let err = errno
                        throw CloudTuneError.storageError("写入登录凭据临时文件失败 (errno=\(err))")
                    }
                }
            }

            if Darwin.fsync(fd) != 0 {
                let err = errno
                throw CloudTuneError.storageError("同步登录凭据临时文件失败 (errno=\(err))")
            }
            let closeRes = Darwin.close(fd)
            fd = -1
            if closeRes != 0 {
                let err = errno
                throw CloudTuneError.storageError("关闭登录凭据临时文件失败 (errno=\(err))")
            }

            var tmpResourceURL = tempURL
            try? tmpResourceURL.setResourceValues(backupExcluded)

            let renameRes = tmpPath.withCString { cTmp in
                targetPath.withCString { cTarget in
                    Darwin.rename(cTmp, cTarget)
                }
            }
            if renameRes != 0 {
                let err = errno
                throw CloudTuneError.storageError("原子替换登录凭据文件失败 (errno=\(err))")
            }
        } catch {
            if fd >= 0 {
                _ = Darwin.close(fd)
            }
            _ = tmpPath.withCString { Darwin.unlink($0) }
            if let ctErr = error as? CloudTuneError {
                throw ctErr
            }
            throw CloudTuneError.storageError("保存本地登录凭据失败: \(error.localizedDescription)")
        }
    }

    package func hasStoredCredential() -> Bool {
        FileManager.default.fileExists(atPath: credentialFileURL.path)
    }

    package func deleteCredential() {
        try? deleteCredentialVerified()
    }

    package func deleteCredentialVerified() throws {
        let targetPath = credentialFileURL.path
        let res = targetPath.withCString { Darwin.unlink($0) }
        if res != 0 {
            let err = errno
            if err != ENOENT {
                throw CloudTuneError.storageError("无法删除本地登录凭据文件 (errno=\(err))")
            }
        }
        if FileManager.default.fileExists(atPath: targetPath) {
            throw CloudTuneError.storageError("本地登录凭据文件删除校验未通过")
        }
    }
}

#if DEBUG
package final class InMemoryKeychainBackend: KeychainBackend, @unchecked Sendable {
    private let lock = NSLock()
    private var stored: PersistedRefreshCredential?
    private var nextReadOverride: KeychainLoadResult?
    private var simulatedSaveError: Error?
    private var simulatedDeleteError: Error?
    private var _readCallCount: Int = 0

    package init(
        _ initial: PersistedRefreshCredential? = nil,
        simulatedSaveError: Error? = nil,
        simulatedDeleteError: Error? = nil
    ) {
        self.stored = initial
        self.simulatedSaveError = simulatedSaveError
        self.simulatedDeleteError = simulatedDeleteError
    }

    package var current: PersistedRefreshCredential? {
        lock.withLock { stored }
    }

    package var readCallCount: Int {
        lock.withLock { _readCallCount }
    }

    package func setNextReadResult(_ result: KeychainLoadResult?) {
        lock.withLock { nextReadOverride = result }
    }

    package func setSaveError(_ error: Error?) {
        lock.withLock { simulatedSaveError = error }
    }

    package func setDeleteError(_ error: Error?) {
        lock.withLock { simulatedDeleteError = error }
    }

    package func hasStoredCredential() -> Bool {
        lock.withLock { stored != nil }
    }

    package func readCredential() -> KeychainLoadResult {
        lock.withLock {
            _readCallCount += 1
            if let nextReadOverride {
                return nextReadOverride
            }
            if let stored {
                return .found(stored)
            }
            return .notFound
        }
    }

    package func saveCredential(_ credential: PersistedRefreshCredential) throws {
        try lock.withLock {
            if let simulatedSaveError {
                throw simulatedSaveError
            }
            stored = credential
            nextReadOverride = nil
        }
    }

    package func deleteCredential() {
        lock.withLock {
            if simulatedDeleteError != nil {
                return
            }
            stored = nil
            nextReadOverride = nil
        }
    }

    package func deleteCredentialVerified() throws {
        try lock.withLock {
            if let simulatedDeleteError {
                throw simulatedDeleteError
            }
            stored = nil
            nextReadOverride = nil
        }
    }
}
#endif
