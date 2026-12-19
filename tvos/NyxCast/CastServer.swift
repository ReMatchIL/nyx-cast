// Nyx Cast — tiny HTTP receiver on the home network.
//
// Endpoints (port 7788, advertised over Bonjour as _nyxcast._tcp):
//   GET  /            → status JSON
//   POST /play        → body {"url": "...", "title": "..."}  (or a bare URL as text)
//   GET  /play?url=…  → same, handy for quick tests from a browser / curl
//   POST /stop        → stop playback
// Every reply carries CORS headers, so a web page can be a sender too.

import Foundation
import Network

final class CastServer {
    static let port: UInt16 = 7788
    static let serviceType = "_nyxcast._tcp"

    /// Called on the server queue; hop to the main actor yourself.
    var onPlay: ((URL, String?) -> Void)?
    var onStop: (() -> Void)?

    private var listener: NWListener?
    private let queue = DispatchQueue(label: "nyxcast.server")
    private var status: [String: Any] = ["playing": false]

    func start() {
        do {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            let l = try NWListener(using: params, on: NWEndpoint.Port(rawValue: Self.port)!)
            l.service = NWListener.Service(name: nil, type: Self.serviceType)
            l.newConnectionHandler = { [weak self] connection in self?.accept(connection) }
            l.stateUpdateHandler = { state in NSLog("[NyxCast] listener state: \(state)") }
            l.start(queue: queue)
            listener = l
        } catch {
            NSLog("[NyxCast] listener failed: \(error)")
        }
    }

    /// Thread-safe status update (shown on GET /).
    func update(playing: Bool, title: String?, url: String?) {
        queue.async {
            self.status = ["playing": playing,
                           "title": title ?? NSNull(),
                           "url": url ?? NSNull()]
        }
    }

    // MARK: - Connections

    private func accept(_ connection: NWConnection) {
        connection.start(queue: queue)
        receive(on: connection, buffer: Data())
    }

    private func receive(on connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, isComplete, error in
            guard let self else { connection.cancel(); return }
            var buffer = buffer
            if let data { buffer.append(data) }

            if let request = HTTPRequest.parse(buffer) {
                self.respond(to: request, on: connection)
            } else if isComplete || error != nil || buffer.count > 1_000_000 {
                connection.cancel()
            } else {
                self.receive(on: connection, buffer: buffer)
            }
        }
    }

    private func respond(to request: HTTPRequest, on connection: NWConnection) {
        if request.method == "OPTIONS" {
            send(status: 204, json: nil, on: connection)
            return
        }

        switch request.path {
        case "/", "/status":
            var body = status
            body["app"] = "Nyx Cast"
            body["version"] = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "?"
            send(status: 200, json: body, on: connection)

        case "/play":
            guard let (url, title) = request.playTarget() else {
                send(status: 400, json: ["ok": false, "error": "need an http(s) url"], on: connection)
                return
            }
            NSLog("[NyxCast] play \(url.absoluteString)")
            onPlay?(url, title)
            send(status: 200, json: ["ok": true, "playing": url.absoluteString], on: connection)

        case "/stop":
            onStop?()
            send(status: 200, json: ["ok": true], on: connection)

        default:
            send(status: 404, json: ["ok": false, "error": "not found"], on: connection)
        }
    }

    private func send(status code: Int, json: [String: Any]?, on connection: NWConnection) {
        let body = json.flatMap { try? JSONSerialization.data(withJSONObject: $0) } ?? Data()
        let reason: String
        switch code {
        case 200: reason = "OK"
        case 204: reason = "No Content"
        case 400: reason = "Bad Request"
        default:  reason = "Not Found"
        }
        var head = "HTTP/1.1 \(code) \(reason)\r\n"
        head += "Content-Type: application/json\r\n"
        head += "Content-Length: \(body.count)\r\n"
        head += "Access-Control-Allow-Origin: *\r\n"
        head += "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
        head += "Access-Control-Allow-Headers: Content-Type\r\n"
        head += "Connection: close\r\n\r\n"

        var packet = Data(head.utf8)
        packet.append(body)
        connection.send(content: packet, completion: .contentProcessed { _ in connection.cancel() })
    }
}

// MARK: - Minimal HTTP/1.1 request parsing

struct HTTPRequest {
    let method: String
    let path: String
    let query: [String: String]
    let body: Data

    /// Returns nil until the whole request (headers + Content-Length body) is in `data`.
    static func parse(_ data: Data) -> HTTPRequest? {
        guard let headerEnd = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        guard let headerText = String(data: data[data.startIndex..<headerEnd.lowerBound], encoding: .utf8) else { return nil }

        let lines = headerText.components(separatedBy: "\r\n")
        let requestLine = lines.first?.split(separator: " ") ?? []
        guard requestLine.count >= 2 else { return nil }

        var contentLength = 0
        for line in lines.dropFirst() {
            let parts = line.split(separator: ":", maxSplits: 1)
            if parts.count == 2, parts[0].trimmingCharacters(in: .whitespaces).lowercased() == "content-length" {
                contentLength = Int(parts[1].trimmingCharacters(in: .whitespaces)) ?? 0
            }
        }

        let bodyStart = headerEnd.upperBound
        guard data.distance(from: bodyStart, to: data.endIndex) >= contentLength else { return nil }
        let body = Data(data[bodyStart..<data.index(bodyStart, offsetBy: contentLength)])

        let target = String(requestLine[1])
        let components = URLComponents(string: "http://nyxcast.local" + target)
        var query: [String: String] = [:]
        for item in components?.queryItems ?? [] {
            query[item.name] = item.value ?? ""
        }

        return HTTPRequest(method: String(requestLine[0]).uppercased(),
                           path: components?.path ?? target,
                           query: query,
                           body: body)
    }

    /// Finds the video URL (and optional title) in the JSON body, a plain-text body, or the query string.
    func playTarget() -> (URL, String?)? {
        var urlString = query["url"]
        var title = query["title"]

        if let json = try? JSONSerialization.jsonObject(with: body) as? [String: Any] {
            urlString = (json["url"] as? String) ?? urlString
            title = (json["title"] as? String) ?? title
        } else if let text = String(data: body, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  text.hasPrefix("http") {
            urlString = text
        }

        guard let s = urlString, let url = URL(string: s),
              let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return nil }
        return (url, title)
    }
}

// MARK: - Local address (shown on screen so a sender can be pointed at it)

enum NetInfo {
    static func localIPv4() -> String? {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return nil }
        defer { freeifaddrs(ifaddr) }

        var found: String?
        for ptr in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let ifa = ptr.pointee
            guard let sa = ifa.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET) else { continue }
            let name = String(cString: ifa.ifa_name)
            guard name.hasPrefix("en") else { continue }

            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                found = String(cString: host)
                if name == "en0" { break }
            }
        }
        return found
    }
}
