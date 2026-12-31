import Foundation

enum PhotoFilter: String, CaseIterable {
    case all = "全部", jpeg = "JPEG", nef = "NEF"
    func includes(raw: Bool) -> Bool {
        self == .all || (raw ? self == .nef : self == .jpeg)
    }
}

enum HotspotAddress {
    static func candidate(_ addresses: [String]) -> String? {
        let unique = Set(addresses)
        guard unique.count == 1, let address = unique.first else { return nil }
        let parts = address.split(separator: ".", omittingEmptySubsequences: false)
        let bytes = parts.compactMap { UInt8($0) }
        guard bytes.count == 4, bytes.map({ String($0) }).joined(separator: ".") == address else { return nil }
        switch (bytes[0], bytes[1]) {
        case (10, _), (172, 16...31), (192, 168), (169, 254): return address
        default: return nil
        }
    }
}

// Owned by the synchronous fetch. Do not count previously cached bytes as traffic.
final class Meter {
    let update: @Sendable (Double, Double) -> Void
    var last: UInt32?
    var time = 0.0
    init(_ update: @escaping @Sendable (Double, Double) -> Void) { self.update = update }
    func sample(_ position: UInt32, _ total: UInt32, now: Double = ProcessInfo.processInfo.systemUptime) {
        guard total > 0, position <= total else { return }
        let elapsed = now - time
        if let last, position >= last, elapsed < 0.2, position < total { return }
        let bytes = max(0, Int(position) - Int(last ?? position))
        update(Double(position) / Double(total), Double(bytes) / max(elapsed, 0.001) / 1e6)
        last = position
        time = now
    }
}

extension Meter {
    func receive(_ c: OpaquePointer, id: UInt32, key: String, path: String) -> Int32 {
        return withExtendedLifetime(self) {
            zl_download_progress(c, id, key, path, { ctx, position, total in
                if let ctx { Unmanaged<Meter>.fromOpaque(ctx).takeUnretainedValue().sample(position, total) }
            }, Unmanaged.passUnretained(self).toOpaque())
        }
    }
}

// Runs on the serial Session actor. Use an isolated folder so testing never
// consumes (or overwrites) a user's resumable download.
enum JPEGCheck {
    struct Failure: LocalizedError {
        let stage: String
        var errorDescription: String? { "JPEG 自检失败 · " + stage }
    }

    static func run(_ c: OpaquePointer, id: UInt32, key: String, size: Int, folder: URL,
                    meter: Meter, decode: (URL) -> Bool) throws -> String {
        let initial = zl_reconnects(c)
        let clock = ProcessInfo.processInfo
        let start = clock.systemUptime
        let count = zl_refresh(c)
        guard count >= 0 else { throw Failure(stage: "读取目录") }
        guard (0..<count).contains(where: { zl_handle(c, $0) == id }) else {
            throw Failure(stage: "照片已移除")
        }
        guard zl_info(c, id) == size, size > 0, String(cString: zl_key(c)) == key else {
            throw Failure(stage: "核对照片信息")
        }
        let name = String(cString: zl_name(c)).lowercased()
        guard name.hasSuffix(".jpeg") || name.hasSuffix(".jpg") else {
            throw Failure(stage: "请只选择一张 JPEG")
        }
        let listed = clock.systemUptime
        let n = zl_thumb(c, id)
        guard n >= 0 || zl_connected(c) != 0 else { throw Failure(stage: "读取缩略图") }
        let thumb = n > 0 ? "收到" : (n < 0 ? "不可用" : "空")
        let fetched = clock.systemUptime
        try Task.checkCancellation()
        let fm = FileManager.default
        let temp = folder.appendingPathComponent(UUID().uuidString, isDirectory: true)
        do { try fm.createDirectory(at: temp, withIntermediateDirectories: false) }
        catch { throw Failure(stage: "创建临时目录") }
        let file = temp.appendingPathComponent("check.jpg")
        let result = Result<String, Error> {
            let begin = clock.systemUptime
            let received = meter.receive(c, id: id, key: key, path: file.path)
            let seconds = max(0.000001, clock.systemUptime - begin)
            try Task.checkCancellation()
            guard received == size else { throw Failure(stage: "接收原图") }
            guard let values = try? file.resourceValues(forKeys: [.fileSizeKey]), values.fileSize == size,
                  let input = try? FileHandle(forReadingFrom: file) else {
                throw Failure(stage: "校验文件长度")
            }
            defer { try? input.close() }
            guard (try? input.read(upToCount: 2)) == Data([0xff, 0xd8]) else {
                throw Failure(stage: "JPEG 文件头异常")
            }
            guard decode(file) else { throw Failure(stage: "系统试解码") }
            let mb = Double(size) / 1e6
            return String(format: "JPEG 自检通过 · 目录 %.0f ms · 缩略图%@ %.0f ms\n原图 %.2f MB · %.0f ms · %.2f MB/s · 重连 %d · 试解码通过",
                          (listed-start)*1000, thumb, (fetched-listed)*1000,
                          mb, seconds*1000, mb/seconds, zl_reconnects(c)-initial)
        }
        do { try fm.removeItem(at: temp) }
        catch { throw Failure(stage: "清理临时目录") }
        return try result.get()
    }
}

// Saved independently of the gallery. Only handles and SHA-256 tags are persisted.
struct BatchEntry: Codable, Equatable {
    let id: UInt32
    let tag: String
}

final class ManualQueue {
    struct Mismatch: LocalizedError {
        var errorDescription: String? { "机身或照片已变化，任务已保留，请检查原相机和存储卡" }
    }
    private let defaults: UserDefaults
    private let key = "manual-v1", cursor = "manual-done"
    private var entries: [BatchEntry] = []
    private var completed = 0
    private var corrupt = false
    var count: Int { corrupt ? -1 : entries.count - completed }

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        guard let data = defaults.data(forKey: key) else { return }
        let offset = defaults.integer(forKey: cursor)
        guard let saved = try? JSONDecoder().decode([BatchEntry].self, from: data),
              (0...saved.count).contains(offset), Set(saved.map(\.id)).count == saved.count,
              saved.allSatisfy({ $0.tag.utf8.count == 64 }) else {
            corrupt = true
            return
        }
        entries = saved
        completed = offset
    }

    func start(_ batch: [BatchEntry], identified: Bool) throws {
        guard identified && !batch.isEmpty else { discard(); return }
        let data = try JSONEncoder().encode(batch)
        completed = 0
        entries = batch
        corrupt = false
        defaults.set(0, forKey: cursor)
        defaults.set(data, forKey: key)
    }

    func remaining() throws -> [BatchEntry] {
        guard !corrupt else { throw Mismatch() }
        return Array(entries.dropFirst(completed))
    }

    func advance() {
        guard count > 0 else { return }
        completed += 1
        if count == 0 { discard() }
        else { defaults.set(completed, forKey: cursor) }
    }

    func discard() {
        entries = []
        completed = 0
        corrupt = false
        defaults.removeObject(forKey: key)
        defaults.removeObject(forKey: cursor)
    }

    static func verify<T>(_ items: [BatchEntry], identified: Bool, handles: Set<UInt32>,
                          lookup: (UInt32) throws -> (T, String)?) throws -> [T] {
        guard identified else { throw Mismatch() }
        return try items.map { entry in
            try Task.checkCancellation()
            guard handles.contains(entry.id), let (photo, tag) = try lookup(entry.id),
                  tag == entry.tag else { throw Mismatch() }
            return photo
        }
    }
}
