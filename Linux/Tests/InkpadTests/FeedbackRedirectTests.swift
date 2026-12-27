import Glibc
import XCTest
@testable import Inkpad

/// MAC-115 on Linux: a feedback post against a real HTTP server on this machine. The shared tests'
/// URLProtocol stub can't report a redirect to swift-corelibs-foundation, so only a server that
/// answers with one shows that the report isn't sent on to the other address. With a per-task
/// delegate it was: `LimitedRequest` is there for that.
final class FeedbackRedirectTests: XCTestCase {
    private var server: LocalServer!

    override func setUpWithError() throws { server = try LocalServer() }
    override func tearDown() { server.stop() }

    func testADirectAnswerCountsAsSent() async {
        let answer = await FeedbackService.send(Data(#"{"a":1}"#.utf8), to: server.url("/feedback"))
        XCTAssertEqual(answer, .sent)
        XCTAssertEqual(server.requests.map(\.line), ["POST /feedback"])
        XCTAssertEqual(server.requests.first?.body, #"{"a":1}"#)
        XCTAssertFalse(server.requests.first?.headers.lowercased().contains("\norigin:") ?? true, "no Origin header")
    }

    /// 307 would repeat the POST with the report; 302 would turn it into a GET whose
    /// `{"ok":true}` would pass for "sent".
    func testARealRedirectIsNotFollowed() async {
        for status in [301, 302, 303, 307, 308] {
            server.reset(redirectStatus: status)
            let answer = await FeedbackService.send(Data("{}".utf8), to: server.url("/feedback"))
            XCTAssertEqual(answer, .later(offline: false), "\(status)")
            XCTAssertEqual(server.requests.map(\.line), ["POST /feedback"], "\(status) is not followed")
        }
    }
}

/// The updater's own network class against the same server.
final class UpdateRedirectTests: XCTestCase {
    private var server: LocalServer!

    override func setUpWithError() throws { server = try LocalServer() }
    override func tearDown() { server.stop() }

    /// Regression: every redirect was followed here, also one to plain HTTP.
    func testARedirectToHTTPIsNotFollowed() async throws {
        for status in [301, 302, 307, 308] {
            server.reset(redirectStatus: status)
            let (_, answer) = try await URLSessionUpdateNetwork(version: "1.1.10").data(from: server.url("/feedback"))
            XCTAssertEqual(answer, status)
            XCTAssertEqual(server.requests.map(\.line), ["GET /feedback"], "\(status) is not followed")
        }
    }

    func testAnEndlessAnswerIsCutOff() async {
        server.reset(redirectStatus: nil, endless: true)
        do {
            _ = try await URLSessionUpdateNetwork(version: "1.1.10").data(from: server.url("/latest"))
            XCTFail("accepted")
        } catch { XCTAssertEqual(error as? UpdateError, .malformedRelease) }
        server.reset(redirectStatus: nil, endless: true)
        let answer = await FeedbackService.send(Data("{}".utf8), to: server.url("/feedback"))
        XCTAssertEqual(answer, .later(offline: false))
    }
}

/// Listens on 127.0.0.1 and answers `{"ok":true}`; with a redirect status, `/feedback` points to `/catch`.
/// `endless`: the answer goes on until the client hangs up (or 100 MB went out).
private final class LocalServer: @unchecked Sendable {
    struct Request {
        var line: String
        var headers: String
        var body: String
    }

    private let listener: Int32
    private let port: UInt16
    private let lock = NSLock()
    private var received: [Request] = []
    private var redirectStatus: Int?
    private var endless = false

    var requests: [Request] { lock.withLock { received } }

    func url(_ path: String) -> URL { URL(string: "http://127.0.0.1:\(port)\(path)")! }

    func reset(redirectStatus: Int?, endless: Bool = false) {
        lock.withLock {
            received = []
            self.redirectStatus = redirectStatus
            self.endless = endless
        }
    }

    init() throws {
        let fd = socket(AF_INET, Int32(SOCK_STREAM.rawValue), 0)
        guard fd >= 0 else { throw POSIXError(.EIO) }
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        address.sin_port = 0  // any free port
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        let ready = withUnsafeMutablePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, length) == 0 && listen(fd, 8) == 0 && getsockname(fd, $0, &length) == 0
            }
        }
        guard ready else {
            close(fd)
            throw POSIXError(.EADDRNOTAVAIL)
        }
        listener = fd
        port = UInt16(bigEndian: address.sin_port)
        Thread.detachNewThread { [self] in
            while true {
                let client = accept(fd, nil, nil)
                guard client >= 0 else { return }
                serve(client)
                close(client)
            }
        }
    }

    func stop() {
        shutdown(listener, Int32(SHUT_RDWR))  // wakes accept
        close(listener)
    }

    private func serve(_ client: Int32) {
        var patience = timeval(tv_sec: 5, tv_usec: 0)
        setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &patience, socklen_t(MemoryLayout<timeval>.size))
        var data = Data(), buffer = [UInt8](repeating: 0, count: 4096)
        let blankLine = Data("\r\n\r\n".utf8)
        var head = "", body = Data()
        while true {
            let count = recv(client, &buffer, buffer.count, 0)
            guard count > 0 else { return }
            data.append(contentsOf: buffer[0..<count])
            guard let end = data.range(of: blankLine) else { continue }
            head = String(decoding: data[..<end.lowerBound], as: UTF8.self)
            body = Data(data[end.upperBound...])
            let expected = head.components(separatedBy: "\r\n")
                .first { $0.lowercased().hasPrefix("content-length:") }
                .flatMap { Int($0.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)) } ?? 0
            if body.count >= expected { break }
        }
        let lines = head.components(separatedBy: "\r\n")
        let line = lines[0].split(separator: " ").prefix(2).joined(separator: " ")
        let status = lock.withLock { () -> Int? in
            received.append(Request(line: line, headers: "\n" + lines.dropFirst().joined(separator: "\n"),
                                    body: String(decoding: body, as: UTF8.self)))
            return redirectStatus
        }
        if lock.withLock({ endless }) {
            let head = Array("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n".utf8)
            _ = send(client, head, head.count, Int32(MSG_NOSIGNAL))
            let spaces = [UInt8](repeating: 0x20, count: 64 * 1024)
            for _ in 0..<1600 where send(client, spaces, spaces.count, Int32(MSG_NOSIGNAL)) <= 0 { return }
            return
        }
        let json = #"{"ok":true}"#
        var answer = "HTTP/1.1 200 OK\r\n"
        if let status, line.hasSuffix(" /feedback") {
            answer = "HTTP/1.1 \(status) Redirect\r\nLocation: \(url("/catch").absoluteString)\r\n"
        }
        answer += "Content-Type: application/json\r\nContent-Length: \(json.utf8.count)\r\nConnection: close\r\n\r\n\(json)"
        let bytes = Array(answer.utf8)
        _ = send(client, bytes, bytes.count, Int32(MSG_NOSIGNAL))
    }
}
