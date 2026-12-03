import Foundation
import CryptoKit

struct Registration: Decodable {
    let tenant: String
    let show: String
    let ticket: String
    let ck: String
    let nonce: String
    let keyVersion: Int
    let until: Int
    let permit: String
    let appAttest: Bool?

    static func parse(_ qr: String, expectedTicket: String) -> Self? {
        guard qr.hasPrefix("ER1."), qr.utf8.count <= 2000, let bytes = B64U.decode(String(qr.dropFirst(4))),
              let reg = try? JSONDecoder().decode(Self.self, from: bytes), reg.ck == expectedTicket,
              reg.keyVersion > 0, Entrust.now() <= reg.until,
              B64U.decode(reg.nonce)?.count == 32 else { return nil }
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-")
        guard [reg.tenant, reg.show, reg.ticket, reg.nonce, reg.ck].allSatisfy({
            (1...64).contains($0.utf8.count) && $0.unicodeScalars.allSatisfy(allowed.contains)
        }) else { return nil }
        return reg
    }

    enum Failure: Error { case disabled, rejected }

    func submit() async throws {
        guard appAttest == true else { throw Failure.disabled }
        let key = try DeviceKey.create()
        let pk = B64U.encode(Entrust.spki(key))
        let binding = Data("""
        ["ENTRUST-registration-v1","\(tenant)","\(show)","\(ck)",\(keyVersion),"\(nonce)","\(pk)"]
        """.utf8)
        let der = try DeviceKey.sign(binding, reason: "표에 이 아이폰을 등록하려면 얼굴을 확인해 주세요")
        let sig = try P256.Signing.ECDSASignature(derRepresentation: der).rawRepresentation
        guard let proof = try await AppAttest.attest(enabled: true, clientData: binding),
              let endpoint = URL(string: "https://\(Entrust.rp)/_fn/operations") else { throw Failure.rejected }
        let common: [String: Any] = [
            "platform": "ios", "tenant": tenant, "show": show, "ticket": ticket, "nonce": nonce,
            "keyVersion": keyVersion, "until": until, "permit": permit, "pk": pk,
        ]
        var attestation = common
        attestation["action"] = "ticket.register"
        attestation["sig"] = B64U.encode(sig)
        attestation["keyId"] = proof.keyId
        attestation["attestation"] = proof.attestation
        attestation["requestKey"] = B64U.encode(Data(SHA256.hash(data: binding)))
        let started = try await send(attestation, to: endpoint)
        guard started["assertionRequired"] as? Bool == true else { throw Failure.rejected }

        let assertionData = Data("ENTRUST-app-attest-register|v1|".utf8) + binding
        guard let assertion = try await AppAttest.assertRequest(enabled: true, keyId: proof.keyId, clientData: assertionData) else {
            throw Failure.rejected
        }
        var followup = common
        followup["action"] = "ticket.assert"
        followup["assertion"] = assertion
        followup["requestKey"] = B64U.encode(Data(SHA256.hash(data: assertionData)))
        let answer = try await send(followup, to: endpoint)
        guard answer["registered"] as? Bool == true else { throw Failure.rejected }
    }

    private func send(_ body: [String: Any], to endpoint: URL) async throws -> [String: Any] {
        var request = URLRequest(url: endpoint, timeoutInterval: 15)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let session = URLSession(configuration: .ephemeral, delegate: NoRegistrationRedirect(), delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        let (data, response): (Data, URLResponse)
        do { (data, response) = try await session.data(for: request) }
        catch { (data, response) = try await session.data(for: request) }
        guard (response as? HTTPURLResponse)?.statusCode == 200,
              let answer = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              answer["ok"] as? Bool == true else { throw Failure.rejected }
        return answer
    }
}

private final class NoRegistrationRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
