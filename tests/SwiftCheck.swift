import Foundation

// The native callback is synchronous and serial, including on Linux.
final class Samples: @unchecked Sendable {
    var values = [(Double, Double)]()
}

@main
struct SwiftCheck {
    static func main() throws {
        let samples = Samples()
        let meter = Meter { samples.values.append(($0, $1)) }
        meter.sample(2_000_000, 4_000_000, now: 1)
        meter.sample(2_100_000, 4_000_000, now: 1.1)
        meter.sample(3_000_000, 4_000_000, now: 1.5)
        meter.sample(0, 4_000_000, now: 1.6)
        precondition(samples.values.count == 3)
        precondition(samples.values[0] == (0.5, 0))
        precondition(samples.values[1] == (0.75, 2))
        precondition(samples.values[2] == (0, 0))

        guard let core = zl_create(), let port = UInt16(CommandLine.arguments[1]) else {
            fatalError("无法启动模拟测试")
        }
        defer { zl_destroy(core) }
        zl_set_recovery(core, 1)
        let guid = [UInt8](repeating: 0, count: 16)
        precondition(zl_connect(core, "127.0.0.1", port, guid) == 0)
        if CommandLine.arguments.count == 4 {
            let mode = CommandLine.arguments[3]
            let handle: UInt32 = mode == "probe-raw" ? 3 : 4
            precondition(zl_refresh(core) == 4)
            let size = zl_info(core, handle)
            precondition(size > 0)
            let key = String(cString: zl_key(core))
            if mode == "probe-warm" { precondition(zl_thumb(core, handle) > 0) }
            do {
                let directory = URL(fileURLWithPath: CommandLine.arguments[2], isDirectory: true)
                let result = try JPEGCheck.run(core, id: handle, key: key, size: Int(size),
                                               folder: directory, meter: meter) { _ in mode != "probe-decode" }
                print(result)
            } catch let failure as JPEGCheck.Failure {
                print(failure.localizedDescription)
            }
            return
        }
        let size = zl_info(core, 3)
        precondition(size > 0)
        let key = String(cString: zl_key(core))
        let path = CommandLine.arguments[2]
        let bridge = Meter { samples.values.append(($0, $1)) }
        precondition(bridge.receive(core, id: 3, key: key, path: path) == size)
        precondition(samples.values.last?.0 == 1 && zl_reconnects(core) == 1)
        precondition(zl_connected(core) != 0)
    }
}
