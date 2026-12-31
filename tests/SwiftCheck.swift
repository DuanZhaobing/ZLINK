import Foundation

// The native callback is synchronous and serial, including on Linux.
final class Samples: @unchecked Sendable {
    var values = [(Double, Double)]()
}

@main
struct SwiftCheck {
    static func checkQueue(identified: Bool) throws {
        let suite = "zlink-test-" + UUID().uuidString
        let db = UserDefaults(suiteName: suite)!
        defer { db.removePersistentDomain(forName: suite) }
        let items = [BatchEntry(id: 4, tag: String(repeating: "a", count: 64)),
                     BatchEntry(id: 3, tag: String(repeating: "b", count: 64)),
                     BatchEntry(id: 2, tag: String(repeating: "c", count: 64))]
        let first = ManualQueue(defaults: db)
        try first.start(items, identified: identified)
        guard identified else { precondition(first.count == 0); return }
        first.advance()
        let queue = ManualQueue(defaults: db)
        let rest = try queue.remaining()
        precondition(rest == Array(items.dropFirst()))
        let ids: [UInt32] = try ManualQueue.verify(rest, identified: true, handles: [2,3,4]) { id in
            (id, items.first { $0.id == id }!.tag)
        }
        precondition(ids == [3,2])
        for mode in ["other", "missing", "changed"] {
            do {
                let _: [UInt32] = try ManualQueue.verify(rest, identified: mode != "other",
                                                      handles: mode == "missing" ? [3] : [2,3]) { id in
                    (id, id == 2 ? items[0].tag : items[1].tag)
                }
                fatalError("unsafe restore")
            } catch is ManualQueue.Mismatch { precondition(queue.count == 2) }
        }
        queue.advance()
        queue.advance()
        precondition(ManualQueue(defaults: db).count == 0)
        db.set(Data([0]), forKey: "manual-v1")
        let damaged = ManualQueue(defaults: db)
        precondition(damaged.count == -1)
        damaged.discard()
        precondition(ManualQueue(defaults: db).count == 0)
    }

    static func main() throws {
        if CommandLine.arguments.dropFirst().first == "filter" {
            let items = [false, true, false]
            precondition(items.filter { PhotoFilter.all.includes(raw: $0) } == items)
            precondition(items.filter { PhotoFilter.jpeg.includes(raw: $0) } == [false, false])
            precondition(items.filter { PhotoFilter.nef.includes(raw: $0) } == [true])
            return
        }
        if CommandLine.arguments.dropFirst().first == "hotspot" {
            for ip in ["10.1.2.3", "192.168.0.1", "172.16.1.1", "172.31.0.1", "169.254.1.1"] {
                precondition(HotspotAddress.candidate([ip, ip]) == ip)
            }
            for ip in ["127.0.0.1", "172.15.1.1", "172.32.1.1", "8.8.8.8", "10.1.01.1", "10.0.1.", "10.0.1.256"] {
                precondition(HotspotAddress.candidate([ip]) == nil)
            }
            precondition(HotspotAddress.candidate([]) == nil)
            precondition(HotspotAddress.candidate(["192.168.1.1", "10.0.0.1"]) == nil)
            return
        }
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
            if mode.hasPrefix("queue-") {
                let identified = zl_identified(core) != 0
                precondition(identified == (mode == "queue-ok"))
                try checkQueue(identified: identified)
                return
            }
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
