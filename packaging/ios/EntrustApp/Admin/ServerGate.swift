import Foundation
import CryptoKit
import Security

struct GateServerConfig: Codable, Equatable {
    var endpoint = ""
    var tenant = ""
    var show = ""
    var token = ""
    var signer = ""
    var gate = "1"

    func validate() throws {
        guard let url = URLComponents(string: endpoint), url.scheme == "https", url.host != nil,
              url.user == nil, url.password == nil, url.fragment == nil, url.query == nil,
              [tenant, show].allSatisfy({ $0.range(of: "^[A-Za-z0-9_-]{1,64}$", options: .regularExpression) != nil }),
              gate.range(of: "^[A-Za-z0-9-]{1,16}$", options: .regularExpression) != nil,
              token.range(of: "^[A-Za-z0-9_-]{43}$", options: .regularExpression) != nil,
              B64U.decode(signer)?.count == 44 else { throw ServerGateError.invalid }
    }
}

enum ServerGateError: Error { case invalid, rejected, storage, pending }

struct ManifestEnvelope: Codable {
    var manifest: String
    var signature: String

    func open(_ config: GateServerConfig, gate: String) throws -> GateManifest {
        let prefix: [UInt8] = [0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0]
        guard let key = B64U.decode(config.signer), key.count == 44, key.starts(with: prefix),
              let sig = B64U.decode(signature),
              try Curve25519.Signing.PublicKey(rawRepresentation: Data(key.dropFirst(prefix.count)))
                 .isValidSignature(sig, for: Data(("ENTRUST-manifest|v1|" + manifest).utf8)) else {
            throw ServerGateError.invalid
        }
        let decoded = try JSONDecoder().decode(GateManifest.self, from: Data(manifest.utf8))
        guard decoded.tenant == config.tenant, decoded.show == config.show, decoded.gate == gate,
              decoded.expiresAt <= decoded.showEndsAt,
              Set(decoded.entries.map(\.ticket)).count == decoded.entries.count else { throw ServerGateError.invalid }
        return decoded
    }
}

struct GateManifest: Decodable {
    let tenant: String
    let show: String
    let gate: String
    let issuedAt: Int
    let expiresAt: Int
    let showEndsAt: Int
    let entries: [ManifestEntry]

    func valid(_ now: Int) -> Bool { now >= issuedAt - 5 && now <= expiresAt }
}

struct ManifestEntry: Decodable {
    struct Proof: Decodable { let org: String; let rp: String }
    struct Summary: Decodable { let ck: String; let qty: Int }
    let ticket: String
    let keyVersion: Int
    let pk: String?
    let cancelled: Bool
    let channel: String
    let used: Int
    let deviceProof: Proof?
    let summary: Summary
    let terms: Terms?

    enum CodingKeys: String, CodingKey { case ticket, keyVersion, pk, cancelled, channel, used, deviceProof, terms }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        ticket = try c.decode(String.self, forKey: .ticket)
        keyVersion = try c.decode(Int.self, forKey: .keyVersion)
        pk = try c.decodeIfPresent(String.self, forKey: .pk)
        cancelled = try c.decode(Bool.self, forKey: .cancelled)
        channel = try c.decode(String.self, forKey: .channel)
        used = try c.decode(Int.self, forKey: .used)
        deviceProof = try c.decodeIfPresent(Proof.self, forKey: .deviceProof)
        summary = try c.decode(Summary.self, forKey: .terms)
        terms = channel == "entrust" ? try c.decode(Terms.self, forKey: .terms) : nil
    }

    var lock: GateLock? {
        guard let terms, let pk, let deviceProof else { return nil }
        return GateLock(terms: terms, pk: pk, rp: deviceProof.rp, org: deviceProof.org, shopName: "")
    }
}

struct GateServerRecord: Codable {
    let show: String
    let ticket: String
    let requestKey: String
    let gate: String
    let kind: String
    let keyVersion: Int
    let scannedAt: Int
    let sig: String
    let count: Int?
    let reason: String?

    init(manifest: GateManifest, entry: ManifestEntry, now: Int, amount: Int, reason: String?,
         key: P256.Signing.PrivateKey) throws {
        show = manifest.show
        ticket = entry.ticket
        requestKey = UUID().uuidString.lowercased()
        gate = manifest.gate
        kind = reason == nil ? "pass" : "reject"
        keyVersion = entry.keyVersion
        scannedAt = now
        count = reason == nil ? amount : nil
        self.reason = reason
        let value: Any = reason.map { $0 as Any } ?? amount
        let input: [Any] = ["ENTRUST-gate-record-v1", manifest.tenant, show, ticket, requestKey,
                            gate, kind, value, keyVersion, scannedAt]
        sig = B64U.encode(try key.signature(for: JSONSerialization.data(withJSONObject: input)).rawRepresentation)
    }
}

struct GateServerQueue: Codable {
    var envelope: ManifestEnvelope?
    var rows: [GateServerRecord] = []
    var consumed: [String: Int] = [:]

    func used(_ entry: ManifestEntry) -> Int {
        max(entry.used, consumed[entry.ticket] ?? 0) + rows.filter { $0.ticket == entry.ticket && $0.kind == "pass" }
            .reduce(0) { $0 + ($1.count ?? 0) }
    }

    mutating func acknowledge(_ entry: ManifestEntry, event: GateServerAnswer.Event) throws {
        switch event.kind {
        case "pass":
            guard let used = event.used else { throw ServerGateError.rejected }
            consumed[entry.ticket] = max(entry.used, consumed[entry.ticket] ?? 0, used)
        case "conflict": consumed[entry.ticket] = entry.summary.qty
        case "reject": break
        default: throw ServerGateError.rejected
        }
        rows.removeFirst()
    }
}

struct GateServerAnswer: Decodable {
    struct Event: Decodable { let kind: String; let used: Int? }
    let ok: Bool
    let event: Event?
    let manifest: String?
    let signature: String?
}

@MainActor
final class ServerGate {
    private let service = "entrust-admin-server"
    private let disk = URL.applicationSupportDirectory.appending(path: "gate-server-queue.json")
    private(set) var queue = GateServerQueue()
    private(set) var config: GateServerConfig?
    private(set) var storageAvailable = true

    init() {
        do {
            if let data = try readKeychain("config") {
                config = try JSONDecoder().decode(GateServerConfig.self, from: data)
            }
            if FileManager.default.fileExists(atPath: disk.path) {
                queue = try JSONDecoder().decode(GateServerQueue.self, from: Data(contentsOf: disk))
            }
        } catch { storageAvailable = false }
    }

    private func query(_ name: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: name]
    }

    private func readKeychain(_ name: String) throws -> Data? {
        var criteria = query(name)
        criteria[kSecReturnData as String] = true
        var item: CFTypeRef?
        let status = SecItemCopyMatching(criteria as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = item as? Data else { throw ServerGateError.storage }
        return data
    }

    private func writeKeychain(_ name: String, _ data: Data?) throws {
        let criteria = query(name)
        guard let data else {
            let status = SecItemDelete(criteria as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw ServerGateError.storage }
            return
        }
        let fields = [kSecValueData as String: data]
        var status = SecItemUpdate(criteria as CFDictionary, fields as CFDictionary)
        if status == errSecItemNotFound {
            var newItem = criteria
            newItem[kSecValueData as String] = data
            newItem[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            status = SecItemAdd(newItem as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw ServerGateError.storage }
    }

    func signingKey() throws -> P256.Signing.PrivateKey {
        if let data = try readKeychain("signing") { return try P256.Signing.PrivateKey(rawRepresentation: data) }
        let key = P256.Signing.PrivateKey()
        try writeKeychain("signing", key.rawRepresentation)
        return key
    }

    func configure(_ next: GateServerConfig?) throws {
        guard storageAvailable else { throw ServerGateError.storage }
        var existing = config
        existing?.token = next?.token ?? ""
        let sameScope = next != nil && existing == next
        guard sameScope || queue.rows.isEmpty else { throw ServerGateError.pending }
        if next == config { return }
        try next?.validate()
        if !sameScope { try save(GateServerQueue()) }
        try writeKeychain("config", try next.map { try JSONEncoder().encode($0) })
        config = next
    }

    func save(_ next: GateServerQueue) throws {
        try FileManager.default.createDirectory(at: disk.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONEncoder().encode(next).write(to: disk, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        var local = disk
        var resourceValues = URLResourceValues()
        resourceValues.isExcludedFromBackup = true
        try? local.setResourceValues(resourceValues)
        queue = next
    }

    func request(_ action: String, fields: [String: Any]) async throws -> GateServerAnswer {
        guard let config, let url = URL(string: config.endpoint) else { throw ServerGateError.invalid }
        var request = URLRequest(url: url, timeoutInterval: 8)
        request.httpMethod = "POST"
        request.setValue("Bearer " + config.token, forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        var body = fields
        body["action"] = action
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let session = URLSession(configuration: .ephemeral, delegate: GateNoRedirect(), delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode),
              data.count <= 8_000_000, let answer = try? JSONDecoder().decode(GateServerAnswer.self, from: data),
              answer.ok else { throw ServerGateError.rejected }
        return answer
    }
}

private final class GateNoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
