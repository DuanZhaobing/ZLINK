import Foundation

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
