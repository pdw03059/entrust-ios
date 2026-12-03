import Foundation
import CryptoKit
import DeviceCheck

enum AppAttest {
    enum Failure: Error {
        case unsupported, invalidChallenge
    }

    // The server supplies the exact bytes binding the one-time challenge to the registration/action.
    // Callers enable this only after receiving a configured policy from the server.
    static func attest(enabled: Bool, clientData: Data) async throws -> (keyId: String, attestation: String)? {
        if !enabled { return nil }
        guard !clientData.isEmpty else { throw Failure.invalidChallenge }
        let service = DCAppAttestService.shared
        guard service.isSupported else { throw Failure.unsupported }
        let keyId = try await service.generateKey()
        let proof = try await service.attestKey(keyId, clientDataHash: Data(SHA256.hash(data: clientData)))
        return (keyId, B64U.encode(proof))
    }

    static func assertRequest(enabled: Bool, keyId: String, clientData: Data) async throws -> String? {
        if !enabled { return nil }
        guard !clientData.isEmpty else { throw Failure.invalidChallenge }
        let service = DCAppAttestService.shared
        guard service.isSupported else { throw Failure.unsupported }
        let proof = try await service.generateAssertion(keyId, clientDataHash: Data(SHA256.hash(data: clientData)))
        return B64U.encode(proof)
    }
}
