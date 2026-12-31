import Foundation
import CryptoKit
import Photos
import SwiftUI
import UIKit
import ImageIO

struct Photo: Identifiable {
    let id: UInt32
    let name: String
    let key: String
    let size: Int
    var raw: Bool { name.lowercased().hasSuffix(".nef") }
    let tag: String
    let sessionID: UUID
}

struct LinkError: LocalizedError {
    let reason: String
    init(_ text: String) { reason = text }
    var errorDescription: String? { reason }
}

private func scaled(_ source: CGImageSource?, limit: Int) -> UIImage? {
    guard let source else { return nil }
    let options: [CFString: Any] = [
        kCGImageSourceCreateThumbnailFromImageAlways: true,
        kCGImageSourceThumbnailMaxPixelSize: limit,
        kCGImageSourceCreateThumbnailWithTransform: true,
        kCGImageSourceShouldCacheImmediately: true
    ]
    guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
    return UIImage(cgImage: image)
}

// The C++ session and its borrowed buffers never leave this actor.
actor Session {
    private var core: OpaquePointer?
    private var lastReport = "尚未连接"
    private var sessionID = UUID()
    func report() -> String {
        if let c = core { return String(cString: zl_report(c)) }
        return lastReport
    }
    func connected() -> Bool {
        guard let c = core else { return false }
        return zl_connected(c) != 0
    }
    private let thumbnails = NSCache<NSString, UIImage>()
    init() {
        thumbnails.totalCostLimit = 16 << 20
        thumbnails.countLimit = 128
    }
    deinit { if let c = core { zl_destroy(c) } }
    func close() {
        if let c = core {
            lastReport = String(cString: zl_report(c))
            zl_destroy(c)
        }
        sessionID = UUID()
        core = nil
        thumbnails.removeAllObjects()
    }

    private func checked(_ result: Int32, _ c: OpaquePointer) throws -> Int {
        guard result >= 0 else { throw LinkError(String(cString: zl_error(c))) }
        return Int(result)
    }

    func open(_ address: String, hotspot: Bool) throws -> String {
        close()
        guard let c = zl_create() else { throw LinkError("无法初始化通信模块") }
        core = c
        zl_set_recovery(c, 1)
        zl_require_nikon(c, hotspot ? 1 : 0)
        let defaults = UserDefaults.standard
        let id = defaults.string(forKey: "install").flatMap { UUID(uuidString: $0) } ?? UUID()
        defaults.set(id.uuidString, forKey: "install")
        var bytes = id.uuid
        let result = withUnsafeBytes(of: &bytes) { buffer in
            zl_connect(c, address, 15740, buffer.bindMemory(to: UInt8.self).baseAddress)
        }
        _ = try checked(result, c)
        return String(cString: zl_model(c))
    }

    func handles() throws -> [UInt32] {
        guard let c = core else { throw LinkError("请重新连接") }
        let count = try checked(zl_refresh(c), c)
        var seen = Set<UInt32>()
        return (0..<count).reversed().compactMap {
            let id = zl_handle(c, Int32($0))
            return seen.insert(id).inserted ? id : nil
        }
    }

    func identified() -> Bool {
        guard let c = core else { return false }
        return zl_identified(c) != 0
    }
    func restore(_ entries: [BatchEntry]) throws -> [Photo] {
        let ids = Set(try handles())
        return try ManualQueue.verify(entries, identified: identified(), handles: ids) { id in
            guard let photo = try self.item(id) else { return nil }
            return (photo, photo.tag)
        }
    }

    enum Capture: Error { case pending }
    func item(_ id: UInt32, watching: Bool = false) throws -> Photo? {
        guard let c = core else { throw LinkError("请重新连接") }
        let length = try checked(zl_info(c, id), c)
        if length == 0 && zl_pending(c) != 0 && watching { throw Capture.pending }
        guard length > 0 else { return nil }
        let name = String(cString: zl_name(c))
        if watching && name.lowercased().hasSuffix(".nef") { return nil }
        let key = String(cString: zl_key(c))
        let tag = SHA256.hash(data: Data(key.utf8)).map { String(format: "%02x", $0) }.joined()
        return Photo(id: id, name: name, key: key, size: length, tag: tag, sessionID: sessionID)
    }

    // LazyVGrid starts work only for visible cells. A gallery entry never pins a decoded bitmap.
    func thumbnail(_ photo: Photo) throws -> UIImage? {
        guard let c = core, photo.sessionID == sessionID, !Task.isCancelled, zl_connected(c) != 0 else { return nil }
        let key = photo.key as NSString
        if let cached = thumbnails.object(forKey: key) { return cached }
        let n = zl_thumb(c, photo.id)
        if n < 0 {
            let message = String(cString: zl_error(c))
            if message.hasPrefix("PTP ") { return nil }
            throw LinkError(message)
        }
        guard n > 0, let ptr = zl_bytes(c) else { return nil }
        let data = Data(bytes: ptr, count: Int(n))
        let thumb = scaled(CGImageSourceCreateWithData(data as CFData, nil), limit: 384)
        if let thumb, let cg = thumb.cgImage {
            thumbnails.setObject(thumb, forKey: key, cost: cg.bytesPerRow * cg.height)
        }
        return thumb
    }

    func checkJPEG(_ photo: Photo, update: @escaping @Sendable (Double, Double) -> Void) throws -> String {
        guard let c = core, photo.sessionID == sessionID else { throw LinkError("请重新连接") }
        return try JPEGCheck.run(c, id: photo.id, key: photo.key, size: photo.size,
                                 folder: FileManager.default.temporaryDirectory, meter: Meter(update)) { file in
            scaled(CGImageSourceCreateWithURL(file as CFURL, nil), limit: 512) != nil
        }
    }

    func preview(_ file: URL) -> UIImage? {
        defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
        return scaled(CGImageSourceCreateWithURL(file as CFURL, nil), limit: 2048)
    }

    func fetch(_ photo: Photo, update: @escaping @Sendable (Double, Double) -> Void) throws -> URL {
        guard let c = core, photo.sessionID == sessionID else { throw LinkError("请重新连接") }
        let manager = FileManager.default
        let cache = try manager.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        let folder = cache.appendingPathComponent("ZLink", isDirectory: true)
            .appendingPathComponent(photo.tag, isDirectory: true)
        try manager.createDirectory(at: folder, withIntermediateDirectories: true)
        let file = folder.appendingPathComponent(photo.name)
        let meter = Meter(update)
        let result = meter.receive(c, id: photo.id, key: photo.key, path: file.path)
        let count = try checked(result, c)
        let length = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize
        guard count == photo.size, length == count else { throw LinkError("原图长度校验失败") }
        return file
    }
}

@MainActor
final class Gallery: ObservableObject {
    struct Preview: Identifiable {
        let photo: Photo
        let image: UIImage?
        let fallback: UIImage?
        var id: UInt32 { photo.id }
    }
    @Published var preview: Preview?
    @Published var fraction: Double?
    @Published var speed = 0.0
    private var transferID = 0

    private func beginMeter() -> @Sendable (Double, Double) -> Void {
        transferID += 1
        let token = transferID
        fraction = 0
        speed = 0
        return { [weak self] value, rate in
            Task { @MainActor in
                guard let self, token == self.transferID else { return }
                self.fraction = value
                self.speed = rate
            }
        }
    }
    private func download(_ photo: Photo) async throws -> URL {
        let update = beginMeter()
        defer { transferID += 1; fraction = nil }
        return try await session.fetch(photo, update: update)
    }

    private var lastCheck = ""
    func checkJPEG() {
        guard !automatic, selection.count == 1,
              let photo = photos.first(where: { selection.contains($0.id) }), !photo.raw else {
            note = "自检前请只选一张 JPEG，包括筛选隐藏的选择"
            return
        }
        run {
            self.note = "自检中 · 核对目录并重新读取 JPEG"
            self.lastCheck = ""
            let update = self.beginMeter()
            defer { self.transferID += 1; self.fraction = nil }
            do {
                self.lastCheck = try await self.session.checkJPEG(photo, update: update)
            } catch let error as JPEGCheck.Failure {
                self.lastCheck = error.localizedDescription
                throw error
            }
            self.note = "JPEG 自检通过 · 未写入相册"
            self.diagnose()
        }
    }

    func show(_ photo: Photo) {
        run {
            self.note = "读取大图 · " + photo.name
            let url = try await self.download(photo)
            let image = await self.session.preview(url)
            try Task.checkCancellation()
            let fallback = image == nil ? try await self.session.thumbnail(photo) : nil
            self.preview = Preview(photo: photo, image: image, fallback: fallback)
            self.note = "点选照片 · 长按预览"
        }
    }

    @Published var diagnostics = ""
    private var events = [String]()
    private func record(_ stage: String) async {
        let report = await session.report()
        events = Array((events + [stage + " · " + report]).suffix(6))
    }
    func diagnose() {
        Task {
            let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "?"
            let current = await session.report()
            diagnostics = (["ZLink iOS " + version + " · iOS " + UIDevice.current.systemVersion,
                            "当前 · " + current, lastCheck] + events).filter { !$0.isEmpty }.joined(separator: "\n")
        }
    }
    func thumbnail(_ photo: Photo) async -> UIImage? {
        do { return try await session.thumbnail(photo) }
        catch {
            if !Task.isCancelled && !(model.isEmpty) {
                await record("缩略图异常")
                if !busy { stopAuto() }
                note = "读取缩略图中断，请断开后重连"
            }
            return nil
        }
    }

    private let manual = ManualQueue()
    @Published private(set) var unfinished = 0

    init() { unfinished = manual.count }

    func discardBatch() {
        guard !busy else { return }
        manual.discard()
        unfinished = 0
        note = "已清除任务记录，相册和续传文件保留"
    }

    func resumeBatch() {
        guard !automatic && unfinished > 0 else { return }
        run {
            self.note = "正在核对原机和未完成的照片…"
            let entries = try self.manual.remaining()
            let batch = try await self.session.restore(entries)
            try Task.checkCancellation()
            try await self.authorize()
            try await self.importBatch(batch, manual: true)
        }
    }

    @Published var photos = [Photo]()
    @Published var selection = Set<UInt32>()
    @Published var model = ""
    @Published var note = "直连相机热点后，确认地址即可连接。"
    @Published private(set) var photoAccess = PHPhotoLibrary.authorizationStatus(for: .addOnly)
    var needsPhotoSettings: Bool { photoAccess == .denied || photoAccess == .restricted }
    var photoAccessLabel: String {
        switch photoAccess {
        case .authorized, .limited: return "可添加照片"
        case .denied, .restricted: return "添加照片受限"
        default: return "保存时询问"
        }
    }
    @Published var busy = false
    @Published var automatic = false
    @Published var remaining = 0
    @Published var completed = 0
    @Published var total = 0
    @Published var saved = Set(UserDefaults.standard.stringArray(forKey: "saved") ?? [])
    private var pending = [UInt32]()
    private var baseline = Set<UInt32>()
    private let session = Session()
    private var active = true
    private var poll: Task<Void, Never>?
    private var work: Task<Void, Never>?

    func foreground(_ on: Bool) {
        active = on
        if on { photoAccess = PHPhotoLibrary.authorizationStatus(for: .addOnly) }
        if !on && automatic { stopAuto(); work?.cancel(); note = "已离开前台，自动传图已暂停" }
    }
    func stopAuto() {
        automatic = false
        poll?.cancel()
        poll = nil
        UIApplication.shared.isIdleTimerDisabled = busy
    }
    func clearHistory() {
        saved.removeAll()
        UserDefaults.standard.removeObject(forKey: "saved")
        note = "已清空导入记录，相册照片保留"
    }
    private func clear() {
        photos.removeAll()
        selection.removeAll()
        model = ""
        pending.removeAll()
        baseline.removeAll()
        remaining = 0
        stopAuto()
    }

    private func run(_ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        total = 0
        completed = 0
        UIApplication.shared.isIdleTimerDisabled = true
        work = Task {
            defer {
                busy = false
                work = nil
                UIApplication.shared.isIdleTimerDisabled = automatic && active
            }
            do { try await action() }
            catch is CancellationError {
                note = unfinished > 0 ? "已停止 · 上次任务剩余 \(unfinished) 张" : "已停止，已导入的照片保留"
            }
            catch {
                stopAuto()
                await record("操作异常")
                if !(await session.connected()) {
                    clear()
                    await session.close()
                }
                note = error.localizedDescription + " · 可查看诊断"
            }
        }
    }
    func cancel() {
        stopAuto()
        work?.cancel()
        note = "正在结束当前文件操作…"
    }
    func disconnect() {
        run {
            self.clear()
            await self.session.close()
            self.note = "已断开相机"
        }
    }
    func connect(_ ip: String, hotspot: Bool = false) {
        run {
            self.clear()
            self.note = "连接相机中…"
            self.lastCheck = ""
            let start = ProcessInfo.processInfo.systemUptime
            do {
                let address = ip.trimmingCharacters(in: .whitespacesAndNewlines)
                let model = try await self.session.open(address, hotspot: hotspot)
                try Task.checkCancellation()
                let ids = try await self.session.handles()
                try Task.checkCancellation()
                self.model = model
                if hotspot { UserDefaults.standard.set(address, forKey: "address") }
                let ms = Int((ProcessInfo.processInfo.systemUptime - start) * 1000)
                await self.record((hotspot ? "热点识别及目录 " : "连接及目录 ") + "\(ms) ms")
                self.pending = Array(ids.reversed())
                self.remaining = self.pending.count
                try await self.more()
            } catch {
                self.clear()
                await self.session.close()
                throw error
            }
        }
    }
    func load() { run { try await self.more() } }
    private func more() async throws {
        var read = 0
        var added = 0
        while read < 72, added < 18, let id = pending.last {
            try Task.checkCancellation()
            if let p = try await session.item(id) {
                photos.append(p)
                added += 1
            }
            pending.removeLast()
            remaining = pending.count
            read += 1
        }
        guard await session.connected() else { throw LinkError("相机会话已断开") }
        note = photos.isEmpty ? "暂未发现 JPEG 或 NEF" : "已载入 \(photos.count) 张 · 点选 · 长按预览"
    }

    private func authorize() async throws {
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        photoAccess = status
        guard status == .authorized || status == .limited else {
            throw LinkError("请在设置中允许 ZLink 添加照片")
        }
    }
    func save() {
        let chosen = photos.filter { selection.contains($0.id) }
        run {
            try await self.authorize()
            let identified = await self.session.identified()
            try Task.checkCancellation()
            try self.manual.start(chosen.map { BatchEntry(id: $0.id, tag: $0.tag) }, identified: identified)
            self.unfinished = self.manual.count
            try await self.importBatch(chosen, manual: true)
        }
    }
    private func importBatch(_ batch: [Photo], manual track: Bool = false) async throws {
        total = batch.count
        completed = 0
        let start = Date()
        var bytes = 0
        var skipped = 0
        for photo in batch {
            try Task.checkCancellation()
            if saved.contains(photo.tag) { skipped += 1 }
            else {
                note = "\(completed + 1) / \(total) · \(photo.name)"
                let url = try await download(photo)
                try Task.checkCancellation()
                try await PHPhotoLibrary.shared().performChanges {
                    let request = PHAssetCreationRequest.forAsset()
                    let options = PHAssetResourceCreationOptions()
                    options.originalFilename = photo.name
                    request.addResource(with: .photo, fileURL: url, options: options)
                }
                saved.insert(photo.tag)
                UserDefaults.standard.set(Array(saved), forKey: "saved")
                try? FileManager.default.removeItem(at: url.deletingLastPathComponent())
                bytes += photo.size
            }
            if track {
                manual.advance()
                unfinished = manual.count
            }
            selection.remove(photo.id)
            completed += 1
        }
        await record("保存完成")
        let seconds = max(0.001, Date().timeIntervalSince(start))
        let speed = String(format: "%.1f", Double(bytes) / seconds / 1e6)
        note = "已存 \(completed-skipped) 张 · 跳过 \(skipped) 张 · \(speed) MB/s"
    }

    // Take a fresh baseline only after explicit opt-in. Never import the existing card.
    func toggleAuto() {
        if automatic { stopAuto(); note = "已停止自动传图"; return }
        run {
            try await self.authorize()
            self.baseline = Set(try await self.session.handles())
            guard self.active else { return }
            try Task.checkCancellation()
            self.automatic = true
            self.note = "保持前台 · 等待新拍摄的 JPEG"
            self.poll = Task { [weak self] in
                while !Task.isCancelled {
                    do { try await Task.sleep(nanoseconds: 2_000_000_000) }
                    catch { break }
                    guard let self, self.automatic, self.active else { break }
                    self.checkNew()
                }
            }
        }
    }
    private func checkNew() {
        guard automatic && !busy else { return }
        run {
            let ids = try await self.session.handles()
            try Task.checkCancellation()
            let recent = ids.filter { !self.baseline.contains($0) }
            guard recent.count <= 100 else { throw LinkError("新增文件过多，请重新连接并手动选片") }
            var accepted = Set(ids)
            var batch = [Photo]()
            for id in recent.reversed() {
                guard self.automatic && self.active else { return }
                do {
                    guard let item = try await self.session.item(id, watching: true) else { continue }
                    self.photos.removeAll { $0.id == id }
                    self.photos.insert(item, at: 0)
                    batch.append(item)
                    if batch.count == 8 {
                        try await self.importBatch(batch)
                        batch.removeAll(keepingCapacity: true)
                    }
                } catch Session.Capture.pending {
                    accepted.remove(id)
                }
            }
            guard self.automatic && self.active else { return }
            if !batch.isEmpty { try await self.importBatch(batch) }
            self.baseline = accepted
        }
    }
}

#if ZLINK_SIM_CHECK && targetEnvironment(simulator)
// Only compiled for the disposable simulator used by check-mac.sh.
extension Gallery {
    func simulatorCheck() async {
        let marker = URL.documentsDirectory.appendingPathComponent("zlink-check.txt")
        func report(_ stage: String) {
            try? stage.write(to: marker, atomically: true, encoding: .utf8)
        }
        report("home")
        let ready = marker.deletingLastPathComponent().appendingPathComponent("zlink-next")
        for _ in 0..<150 {
            if FileManager.default.fileExists(atPath: ready.path) { break }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        report("connecting")
        connect("127.0.0.1", hotspot: true)
        await work?.value
        guard model.contains("Z50II DEMO"), photos.count == 3, let jpeg = photos.first(where: { !$0.raw })
        else { report("failed: gallery"); return }
        report("gallery")
        guard await thumbnail(jpeg) != nil else { report("failed: thumbnail"); return }
        do {
            _ = try await session.checkJPEG(jpeg) { _, _ in }
        } catch { report("failed: JPEG self-test"); return }
        report("decoded JPEG")
        guard saved.isEmpty else { report("failed: unexpected saved state"); return }
        selection = [jpeg.id]
        save()
        await work?.value
        guard saved == [jpeg.tag], completed == 1, unfinished == 0, selection.isEmpty
        else { report("failed: PhotoKit add"); return }
        report("PhotoKit added JPEG")
        selection = [jpeg.id]
        save()
        await work?.value
        guard completed == 1, saved.count == 1, unfinished == 0, selection.isEmpty
        else { report("failed: duplicate skip"); return }
        guard photos.filter({ PhotoFilter.jpeg.includes(raw: $0.raw) }).count == 2,
              photos.filter({ PhotoFilter.nef.includes(raw: $0.raw) }).count == 1 else {
            report("failed: format filter"); return
        }
        note = "已载入 3 张 · 点选 · 长按预览"
        if let last = photos.last { selection = [last.id] }
        report("passed")
    }
}
#endif
