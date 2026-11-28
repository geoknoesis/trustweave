// DemoBackend.swift
//
// URLSession client supporting both the default demo backend AND dynamic issuer/verifier
// endpoints parsed from QR codes, CoreNFC tags, and `.onOpenURL` deep links.

import Foundation

struct CredentialOffer: Codable {
    let format: String
    let credential: String
    let issuer: String
    let selectivelyDisclosable: [String]?
}

struct PresentationRequestParams: Codable {
    let verifier: String
    let audience: String
    let nonce: String
    let acceptedTypes: [String]
}

struct VerificationCheck: Codable {
    let step: String
    let passed: Bool
    let detail: String?
}

struct VerifiedCredentialView: Codable {
    let type: [String]
    let issuer: String
    let subject: String
    let disclosedClaims: [String: JsonAny]
    let withheldClaimNames: [String]?
}

struct VerificationResponse: Codable {
    let valid: Bool
    let checks: [VerificationCheck]
    let holder: String?
    let credentials: [VerifiedCredentialView]?
}

private struct BackendIdentityResponse: Codable {
    let issuerDids: [String]
}

enum JsonAny: Codable {
    case string(String)
    case number(Double)
    case bool(Bool)
    case array([JsonAny])
    case object([String: JsonAny])
    case null

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if c.decodeNil() { self = .null; return }
        if let v = try? c.decode(Bool.self) { self = .bool(v); return }
        if let v = try? c.decode(Double.self) { self = .number(v); return }
        if let v = try? c.decode(String.self) { self = .string(v); return }
        if let v = try? c.decode([JsonAny].self) { self = .array(v); return }
        if let v = try? c.decode([String: JsonAny].self) { self = .object(v); return }
        throw DecodingError.typeMismatch(JsonAny.self, .init(codingPath: decoder.codingPath, debugDescription: "Unknown JSON value"))
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .null: try c.encodeNil()
        case .bool(let v): try c.encode(v)
        case .number(let v): try c.encode(v)
        case .string(let v): try c.encode(v)
        case .array(let v): try c.encode(v)
        case .object(let v): try c.encode(v)
        }
    }

    var prettyString: String {
        switch self {
        case .string(let v): return v
        case .number(let v): return v == floor(v) ? String(Int64(v)) : String(v)
        case .bool(let v): return v ? "true" : "false"
        case .array, .object:
            if let data = try? JSONEncoder().encode(self), let s = String(data: data, encoding: .utf8) { return s }
            return "?"
        case .null: return "null"
        }
    }
}

enum DemoBackendError: LocalizedError {
    case invalidURL
    case httpStatus(Int)
    case emptyResponse
    case message(String)

    var errorDescription: String? {
        switch self {
        case .invalidURL: return "Configured server URL is invalid."
        case .httpStatus(let code): return "Server responded with HTTP \(code)."
        case .emptyResponse: return "Server returned an empty response."
        case .message(let text): return text
        }
    }
}

private struct PublicClaimResponse: Codable {
    let found: Bool?
    let alreadyClaimed: Bool?
    let offerUri: String?
    let issuerName: String?
    let credentialTypeName: String?
    let error: String?
}

private struct Oid4VciTokenResponse: Codable {
    let access_token: String?
    let c_nonce: String?
    let error: String?
    let error_description: String?
}

final class DemoBackend {

    let baseURL: String

    init(baseURL: String = "http://localhost:3000") {
        self.baseURL = baseURL.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    func receiveCredential(subjectDid: String) async throws -> CredentialOffer {
        guard var components = URLComponents(string: "\(baseURL)/api/demo-issuer/credential") else {
            throw DemoBackendError.invalidURL
        }
        components.queryItems = [URLQueryItem(name: "subject", value: subjectDid)]
        guard let url = components.url else { throw DemoBackendError.invalidURL }
        let (data, response) = try await URLSession.shared.data(from: url)
        try validateStatus(response)
        return try JSONDecoder().decode(CredentialOffer.self, from: data)
    }

    private static let preAuthorizedCodeGrant = "urn:ietf:params:oauth:grant-type:pre-authorized_code"

    func claimIncomingOffer(
        _ offer: IncomingOffer,
        subjectDid: String,
        signProofJwt: ((_ nonce: String, _ audience: String) async throws -> String)? = nil
    ) async throws -> CredentialOffer {
        switch offer {
        case .trustWeaveDirect(let issuerUrl, let endpoint, let studentId):
            let resolvedBase = PayloadRouter.resolveHostUrl(issuerUrl, fallbackBaseUrl: baseURL)
            let path = endpoint.hasPrefix("/") ? endpoint : "/\(endpoint)"
            guard var components = URLComponents(string: "\(resolvedBase)\(path)") else {
                throw DemoBackendError.invalidURL
            }
            var items = [URLQueryItem(name: "subject", value: subjectDid)]
            if let studentId { items.append(URLQueryItem(name: "studentId", value: studentId)) }
            components.queryItems = items
            guard let url = components.url else { throw DemoBackendError.invalidURL }
            let (data, response) = try await URLSession.shared.data(from: url)
            try validateStatus(response)
            return try JSONDecoder().decode(CredentialOffer.self, from: data)

        case .hostedClaim(let claimBaseUrl, let offerCode):
            let resolvedBase = PayloadRouter.resolveHostUrl(claimBaseUrl, fallbackBaseUrl: baseURL)
            let encodedCode = Self.urlEncodePathSegment(offerCode)
            guard let url = URL(string: "\(resolvedBase)/api/public/claim/\(encodedCode)") else {
                throw DemoBackendError.invalidURL
            }
            var req = URLRequest(url: url)
            req.setValue("application/json", forHTTPHeaderField: "Accept")
            let (data, response) = try await URLSession.shared.data(for: req)
            let decoded = try? JSONDecoder().decode(PublicClaimResponse.self, from: data)
            if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
                throw DemoBackendError.message(decoded?.error ?? "Server responded with HTTP \(http.statusCode).")
            }
            guard let claim = decoded else { throw DemoBackendError.emptyResponse }
            guard claim.found == true else {
                throw DemoBackendError.message("This credential invitation is no longer valid or has expired.")
            }
            if claim.alreadyClaimed == true {
                throw DemoBackendError.message("This credential invitation has already been claimed.")
            }
            guard let offerUri = claim.offerUri, !offerUri.isEmpty,
                  let parsedOffer = PayloadRouter.parseIncomingOffer(offerUri),
                  case .oid4VciPreAuthorized(let issuerBase, let code, let configIds) = parsedOffer else {
                throw DemoBackendError.message(claim.error ?? "Could not read the credential offer from this invitation.")
            }
            return try await redeemOid4VciPreAuthorized(
                issuerBase: issuerBase,
                code: code,
                credentialConfigurationIds: configIds,
                signProofJwt: signProofJwt
            )

        case .oid4VciPreAuthorized(let issuerBase, let code, let configIds):
            return try await redeemOid4VciPreAuthorized(
                issuerBase: issuerBase,
                code: code,
                credentialConfigurationIds: configIds,
                signProofJwt: signProofJwt
            )
        }
    }

    private func redeemOid4VciPreAuthorized(
        issuerBase: String,
        code: String,
        credentialConfigurationIds: [String],
        signProofJwt: ((_ nonce: String, _ audience: String) async throws -> String)?
    ) async throws -> CredentialOffer {
        guard let signProofJwt else {
            throw DemoBackendError.message("Wallet proof-of-possession signer is required to redeem OpenID4VCI credential offers.")
        }

        let resolvedIssuer = PayloadRouter.resolveHostUrl(issuerBase, fallbackBaseUrl: baseURL)
        guard let components = URLComponents(string: resolvedIssuer),
              let scheme = components.scheme,
              let host = components.host else {
            throw DemoBackendError.invalidURL
        }
        let port = components.port.map { ":\($0)" } ?? ""
        let origin = "\(scheme)://\(host)\(port)"
        let trimmedPath = components.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let issuerPath = trimmedPath.isEmpty ? "" : "/\(trimmedPath)"

        async let credentialEndpointTask = discoverOid4VciEndpoint(
            metadataUrl: "\(origin)/.well-known/openid-credential-issuer\(issuerPath)",
            field: "credential_endpoint",
            fallback: "\(origin)/credential"
        )
        async let tokenEndpointTask = discoverOid4VciEndpoint(
            metadataUrl: "\(origin)/.well-known/oauth-authorization-server\(issuerPath)",
            field: "token_endpoint",
            fallback: "\(origin)/oauth/token"
        )
        let credentialEndpoint = await credentialEndpointTask
        let tokenEndpoint = await tokenEndpointTask

        guard let tokenUrl = URL(string: tokenEndpoint) else { throw DemoBackendError.invalidURL }
        var tokenReq = URLRequest(url: tokenUrl)
        tokenReq.httpMethod = "POST"
        tokenReq.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        tokenReq.setValue("application/json", forHTTPHeaderField: "Accept")
        let formBody =
            "grant_type=\(Self.urlEncodeFormValue(Self.preAuthorizedCodeGrant))" +
            "&pre-authorized_code=\(Self.urlEncodeFormValue(code))"
        tokenReq.httpBody = Data(formBody.utf8)

        let (tokenData, tokenResp) = try await URLSession.shared.data(for: tokenReq)
        let tokenBody = try? JSONDecoder().decode(Oid4VciTokenResponse.self, from: tokenData)
        let tokenStatus = (tokenResp as? HTTPURLResponse)?.statusCode ?? -1
        guard (200..<300).contains(tokenStatus),
              let accessToken = tokenBody?.access_token, !accessToken.isEmpty,
              let cNonce = tokenBody?.c_nonce, !cNonce.isEmpty else {
            let msg = tokenBody?.error_description ?? tokenBody?.error ?? "Token exchange failed (HTTP \(tokenStatus))."
            throw DemoBackendError.message(msg)
        }

        let proofJwt = try await signProofJwt(cNonce, resolvedIssuer)

        guard let credUrl = URL(string: credentialEndpoint) else { throw DemoBackendError.invalidURL }
        var credReq = URLRequest(url: credUrl)
        credReq.httpMethod = "POST"
        credReq.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        credReq.setValue("application/json", forHTTPHeaderField: "Content-Type")
        credReq.setValue("application/json", forHTTPHeaderField: "Accept")
        var credBody: [String: Any] = [
            "proof": [
                "proof_type": "jwt",
                "jwt": proofJwt,
            ]
        ]
        if let firstConfig = credentialConfigurationIds.first(where: { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }) {
            credBody["credential_configuration_id"] = firstConfig.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        credReq.httpBody = try JSONSerialization.data(withJSONObject: credBody)

        let (credData, credResp) = try await URLSession.shared.data(for: credReq)
        let credStatus = (credResp as? HTTPURLResponse)?.statusCode ?? -1
        let parsedJson = (try? JSONSerialization.jsonObject(with: credData)) as? [String: Any]
        guard (200..<300).contains(credStatus) else {
            let msg = (parsedJson?["error_description"] as? String)
                ?? (parsedJson?["error"] as? String)
                ?? "Credential issuance failed (HTTP \(credStatus))."
            throw DemoBackendError.message(msg)
        }
        guard let rawCredential = parsedJson?["credential"] else {
            throw DemoBackendError.message("Issuer response did not contain a credential.")
        }
        return try parseOid4VciCredential(rawCredential, fallbackIssuer: resolvedIssuer)
    }

    private func discoverOid4VciEndpoint(metadataUrl: String, field: String, fallback: String) async -> String {
        guard let url = URL(string: metadataUrl) else { return fallback }
        var req = URLRequest(url: url)
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        do {
            let (data, response) = try await URLSession.shared.data(for: req)
            guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode),
                  let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                  let value = obj[field] as? String,
                  !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                return fallback
            }
            return PayloadRouter.resolveHostUrl(value.trimmingCharacters(in: .whitespacesAndNewlines), fallbackBaseUrl: baseURL)
        } catch {
            return fallback
        }
    }

    private func parseOid4VciCredential(_ raw: Any, fallbackIssuer: String) throws -> CredentialOffer {
        if let dict = raw as? [String: Any] {
            let data = try JSONSerialization.data(withJSONObject: dict, options: [.sortedKeys])
            let serialized = String(data: data, encoding: .utf8) ?? "{}"
            return parseVcLdDict(dict, serialized: serialized, fallbackIssuer: fallbackIssuer)
        }
        guard let str = raw as? String else {
            throw DemoBackendError.message("Issuer returned an unsupported credential format.")
        }
        let trimmed = str.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasPrefix("{"),
           let data = trimmed.data(using: .utf8),
           let dict = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
            return parseVcLdDict(dict, serialized: trimmed, fallbackIssuer: fallbackIssuer)
        }
        if trimmed.contains("~") {
            let decoded = try SdJwt.decode(trimmed)
            let issuer = (decoded.issuerPayload["iss"] as? String) ?? fallbackIssuer
            return CredentialOffer(
                format: "vc+sd-jwt",
                credential: trimmed,
                issuer: issuer,
                selectivelyDisclosable: decoded.disclosures.map { $0.name }
            )
        }
        let parts = trimmed.split(separator: ".", omittingEmptySubsequences: false)
        if parts.count == 3 {
            let issuer: String
            if let payloadData = Crypto.base64UrlDecode(String(parts[1])),
               let payload = (try? JSONSerialization.jsonObject(with: payloadData)) as? [String: Any],
               let iss = payload["iss"] as? String {
                issuer = iss
            } else {
                issuer = fallbackIssuer
            }
            return CredentialOffer(
                format: "vc+jwt",
                credential: trimmed,
                issuer: issuer,
                selectivelyDisclosable: []
            )
        }
        throw DemoBackendError.message("Issuer returned an unsupported credential format.")
    }

    private func parseVcLdDict(_ dict: [String: Any], serialized: String, fallbackIssuer: String) -> CredentialOffer {
        let issuer: String
        if let s = dict["issuer"] as? String, !s.isEmpty {
            issuer = s
        } else if let issuerObj = dict["issuer"] as? [String: Any], let id = issuerObj["id"] as? String, !id.isEmpty {
            issuer = id
        } else {
            issuer = fallbackIssuer
        }
        return CredentialOffer(
            format: "vc-ld",
            credential: serialized,
            issuer: issuer,
            selectivelyDisclosable: []
        )
    }

    private static let formAllowed: CharacterSet = {
        var set = CharacterSet.alphanumerics
        set.insert(charactersIn: "-._~")
        return set
    }()

    private static func urlEncodeFormValue(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: formAllowed) ?? value
    }

    private static func urlEncodePathSegment(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: formAllowed) ?? value
    }

    /// Fetch the wallet's own configured backend issuer DIDs. Fails closed to an empty set on any error.
    func backendIssuers() async -> Set<String> {
        guard let url = URL(string: "\(baseURL)/api/demo-issuer/identity") else { return [] }
        do {
            let (data, response) = try await URLSession.shared.data(from: url)
            guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
                return []
            }
            let decoded = try JSONDecoder().decode(BackendIdentityResponse.self, from: data)
            guard decoded.issuerDids.count <= 16, decoded.issuerDids.allSatisfy(IssuerTrust.isPlausibleDid) else {
                return []
            }
            return Set(decoded.issuerDids)
        } catch {
            return []
        }
    }

    func fetchPresentationRequest(target: PresentationRequestPayload? = nil) async throws -> PresentationRequestParams {
        let resolvedBase = target.map { PayloadRouter.resolveHostUrl($0.verifierUrl, fallbackBaseUrl: baseURL) } ?? baseURL
        let rawPath = target?.requestEndpoint ?? "/api/demo-verifier/request"
        let path = rawPath.hasPrefix("/") ? rawPath : "/\(rawPath)"
        guard let url = URL(string: "\(resolvedBase)\(path)") else {
            throw DemoBackendError.invalidURL
        }
        let (data, response) = try await URLSession.shared.data(from: url)
        try validateStatus(response)
        return try JSONDecoder().decode(PresentationRequestParams.self, from: data)
    }

    func verify(
        presentation: String,
        format: String,
        expectedNonce: String,
        target: PresentationRequestPayload? = nil
    ) async throws -> VerificationResponse {
        let resolvedBase = target.map { PayloadRouter.resolveHostUrl($0.verifierUrl, fallbackBaseUrl: baseURL) } ?? baseURL
        let rawPath = target?.verifyEndpoint ?? "/api/demo-verifier/verify"
        let path = rawPath.hasPrefix("/") ? rawPath : "/\(rawPath)"
        guard let url = URL(string: "\(resolvedBase)\(path)") else {
            throw DemoBackendError.invalidURL
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let body: [String: String] = [
            "presentation": presentation,
            "format": format,
            "expectedNonce": expectedNonce,
        ]
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, _) = try await URLSession.shared.data(for: req)
        return try JSONDecoder().decode(VerificationResponse.self, from: data)
    }

    private func validateStatus(_ response: URLResponse) throws {
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw DemoBackendError.httpStatus((response as? HTTPURLResponse)?.statusCode ?? -1)
        }
    }
}
