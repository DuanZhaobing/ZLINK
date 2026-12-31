import SwiftUI
import UIKit
import Network
#if ZLINK_HOTSPOT
import NetworkExtension
#endif

// No SSID permission or address scanning. Read the Wi-Fi path only on user action.
private final class CameraWiFi: ObservableObject {
    private let monitor = NWPathMonitor(requiredInterfaceType: .wifi)
    @Published private(set) var available = false
    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let connected = path.status == .satisfied && path.usesInterfaceType(.wifi)
            DispatchQueue.main.async { [weak self] in self?.available = connected }
        }
        monitor.start(queue: DispatchQueue(label: "dev.zlink.wifi-path"))
    }
    deinit { monitor.cancel() }

    var gateway: String? {
        let path = monitor.currentPath
        guard path.status == .satisfied, path.usesInterfaceType(.wifi),
              !path.usesInterfaceType(.other) else { return nil }
        let addresses = path.gateways.compactMap { endpoint -> String? in
            guard case let .hostPort(host, _) = endpoint, case let .ipv4(ip) = host else { return nil }
            return ip.rawValue.map { String($0) }.joined(separator: ".")
        }
        return HotspotAddress.candidate(addresses)
    }
}

@main
struct ZLinkApp: App {
    var body: some Scene { WindowGroup { GalleryView().preferredColorScheme(.dark) } }
}

struct GalleryView: View {
    @StateObject private var gallery = Gallery()
    @StateObject private var wifi = CameraWiFi()
    @State private var proposedIP = ""
    @State private var confirmHotspot = false
    @Environment(\.scenePhase) private var phase
    @AppStorage("address") private var address = "192.168.1.1"
    #if ZLINK_HOTSPOT
    @State private var joining = false
    @State private var setup = false
    @State private var ssid = ""
    @State private var password = ""
    @State private var onlyOnce = true
    #endif
    @State private var confirmResume = false
    @State private var confirmDiscard = false
    @State private var confirmReplace = false
    @State private var confirmCheck = false
    @State private var confirmReset = false
    @State private var filter = PhotoFilter.all
    @Environment(\.openURL) private var openURL
    @FocusState private var editing: Bool
    private let accent = Color(red: 1, green: 0.84, blue: 0.23)
    private var visible: [Photo] { gallery.photos.filter { filter.includes(raw: $0.raw) } }
    private var visibleIDs: Set<UInt32> { Set(visible.map(\.id)) }
    private var allSelected: Bool { !visibleIDs.isEmpty && visibleIDs.isSubset(of: gallery.selection) }
    private var hidden: Int { gallery.selection.subtracting(visibleIDs).count }
    private var chosenBytes: Int {
        gallery.photos.reduce(0) { $0 + (gallery.selection.contains($1.id) ? $1.size : 0) }
    }
    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 12) {
                if gallery.model.isEmpty {
                    connectionPage
                } else {
                    HStack {
                        Label(gallery.model, systemImage: "camera.fill")
                            .font(.subheadline.bold()).lineLimit(1)
                        Spacer()
                        Button("断开") { gallery.disconnect() }.disabled(gallery.busy)
                    }
                }
                if !gallery.model.isEmpty || gallery.busy {
                    statusNote
                }
                if gallery.busy {
                    HStack {
                        if let value = gallery.fraction {
                            ProgressView(value: value)
                            Text(String(format: "%.0f%% · %.2f MB/s", value * 100, gallery.speed)).monospacedDigit()
                        } else if gallery.total > 0 {
                            ProgressView(value: Double(gallery.completed), total: Double(gallery.total))
                            Text("\(gallery.completed)/\(gallery.total)").monospacedDigit()
                        } else {
                            ProgressView()
                            Spacer()
                        }
                        Button("停止") { gallery.cancel() }
                    }.font(.footnote)
                }
                if !gallery.model.isEmpty {
                    ScrollView {
                        if gallery.needsPhotoSettings { photoSettings }
                        tools
                        if gallery.unfinished != 0 && !gallery.busy && !gallery.automatic {
                            queueControls
                        }
                        if visible.isEmpty && !gallery.busy {
                            Label("已加载的照片中没有匹配项", systemImage: "photo.on.rectangle")
                                .font(.callout).foregroundStyle(.secondary).padding(.top, 38)
                        }
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 145), spacing: 10)], spacing: 12) {
                            ForEach(visible) { p in
                                tile(p)
                            }
                        }
                        if gallery.remaining > 0 {
                            Button("加载更多") { gallery.load() }.padding(.vertical, 12)
                        }
                    }.disabled(gallery.busy)
                    if !gallery.selection.isEmpty {
                        if hidden > 0 {
                            HStack {
                                Text("含筛选外的 \(hidden) 张")
                                Spacer()
                                Button("仅保留当前筛选") { gallery.selection.formIntersection(visibleIDs) }
                            }.font(.footnote).disabled(gallery.busy)
                        }
                        Button {
                            if gallery.unfinished == 0 { gallery.save() }
                            else { confirmReplace = true }
                        } label: {
                            Text("保存 \(gallery.selection.count) 张原图 · \(ByteCountFormatter.string(fromByteCount: Int64(chosenBytes), countStyle: .file))")
                                .fontWeight(.semibold).frame(maxWidth: .infinity).padding(.vertical, 7)
                        }
                        .buttonStyle(.borderedProminent).foregroundStyle(.black)
                        .disabled(gallery.busy)
                    }
                }
            }
            .padding(.horizontal).padding(.bottom, 8)
            .navigationTitle("ZLink  快传")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Menu {
                        if !gallery.model.isEmpty {
                            Button("单张 JPEG 自检") { confirmCheck = true }
                        }
                        Button("本机诊断") { gallery.diagnose() }
                        Button("清空已导入记录", role: .destructive) { confirmReset = true }
                    } label: { Image(systemName: "ellipsis.circle") }
                    .disabled(gallery.busy || gallery.automatic)
                }
                ToolbarItemGroup(placement: .keyboard) {
                    Spacer()
                    Button("完成") { editing = false }
                }
            }
            .alert("本机诊断", isPresented: Binding(
                get: { !gallery.diagnostics.isEmpty },
                set: { if !$0 { gallery.diagnostics = "" } }
            )) {
                Button("复制诊断") { [report = gallery.diagnostics] in UIPasteboard.general.string = report }
                Button("关闭", role: .cancel) {}
            } message: { Text(gallery.diagnostics) }
            .sheet(item: $gallery.preview) { entry in
                NavigationStack {
                    VStack(spacing: 16) {
                        if let image = entry.image ?? entry.fallback {
                            Image(uiImage: image).resizable().scaledToFit()
                        }
                        if entry.image == nil {
                            Text(entry.fallback == nil ? "系统无法预览此文件" : "无法解码原图，仅显示缩略图")
                                .foregroundStyle(.secondary)
                        }
                        Button(gallery.selection.contains(entry.id) ? "取消选择" : "选择原图") {
                            toggle(entry.photo)
                            gallery.preview = nil
                        }.buttonStyle(.borderedProminent).foregroundStyle(.black)
                    }
                    .navigationTitle(entry.photo.name).navigationBarTitleDisplayMode(.inline)
                    .toolbar { Button("关闭") { gallery.preview = nil } }
                }.tint(accent)
            }
            .confirmationDialog("仅保存上次未完成的照片，核对机身和文件后开始。", isPresented: $confirmResume, titleVisibility: .visible) {
                Button("继续上次") { gallery.resumeBatch() }
            }
            .confirmationDialog("只清除批次记录，保留相册和续传文件。", isPresented: $confirmDiscard, titleVisibility: .visible) {
                Button("清除任务", role: .destructive) { gallery.discardBatch() }
            }
            .confirmationDialog("用本次选择替换上次未完成的批次记录？", isPresented: $confirmReplace, titleVisibility: .visible) {
                Button("替换并保存") { gallery.save() }
            }
            .confirmationDialog("重新读取所选 JPEG 和缩略图，试解码后清除临时文件。不写入相册。",
                                isPresented: $confirmCheck, titleVisibility: .visible) {
                Button("开始自检") { gallery.checkJPEG() }
            }
            .confirmationDialog("清空记录后可以重复导入，已存照片不会被删除。", isPresented: $confirmReset, titleVisibility: .visible) {
                Button("清空记录", role: .destructive) { gallery.clearHistory() }
            }
            .onChange(of: phase) { value in
                if value != .inactive { gallery.foreground(value == .active) }
            }
        }.tint(accent)
        #if ZLINK_SIM_CHECK && targetEnvironment(simulator)
        .task {
            if ProcessInfo.processInfo.arguments.contains("--zlink-loopback") {
                await gallery.simulatorCheck()
            }
        }
        #endif
    }

    #if ZLINK_HOTSPOT
    private var hotspotSetup: some View {
        NavigationStack {
            Form {
                Section("按相机屏幕填写") {
                    TextField("Wi-Fi 名称（SSID）", text: $ssid)
                        .autocorrectionDisabled().textInputAutocapitalization(.never)
                    SecureField("Wi-Fi 密码", text: $password)
                    Toggle("仅本次加入", isOn: $onlyOnce)
                }
                Section {
                    Button("请求系统加入") { joinHotspot() }
                        .disabled(!(1...32).contains(ssid.utf8.count) || !(8...63).contains(password.utf8.count))
                } footer: {
                    Text("用于 WPA2 个人热点。关闭「仅本次加入」会请求系统保留该网络。ZLink 不在本地记录密码。")
                }
            }
            .navigationTitle("相机热点")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { setup = false }
                }
            }
        }
    }

    private func joinHotspot() {
        let config = NEHotspotConfiguration(ssid: ssid, passphrase: password, isWEP: false)
        config.joinOnce = onlyOnce
        password = ""
        setup = false
        joining = true
        gallery.note = "请确认系统的 Wi-Fi 加入请求"
        Task { @MainActor in
            defer { joining = false }
            do {
                try await NEHotspotConfigurationManager.shared.apply(config)
            } catch {
                let ns = error as NSError
                guard ns.domain == NEHotspotConfigurationErrorDomain &&
                      ns.code == NEHotspotConfigurationError.alreadyAssociated.rawValue else {
                    gallery.note = "未加入热点（系统码 \(ns.code)），可改用系统设置手动连接"
                    return
                }
            }
            gallery.note = "等待 Wi-Fi 就绪…"
            try? await Task.sleep(nanoseconds: 1_200_000_000)
            guard phase == .active else {
                gallery.note = "请在返回应用后点击连接相机"
                return
            }
            filter = .all
            gallery.connect(address)
        }
    }
    #endif

    private var statusNote: some View {
        Text(gallery.note).font(.footnote).foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var photoSettings: some View {
        Button {
            if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
        } label: {
            Label("允许添加照片 · 前往设置", systemImage: "gearshape")
                .font(.callout.weight(.medium)).frame(minHeight: 44)
        }.disabled(gallery.busy)
    }

    private var connectionPage: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(alignment: .center) {
                        VStack(alignment: .leading, spacing: 6) {
                            Text("NIKON  /  Z50II").font(.caption.bold()).tracking(1.6).foregroundStyle(accent)
                            Text("连接相机").font(.largeTitle.bold())
                        }
                        Spacer()
                        Image(systemName: "camera.aperture")
                            .font(.system(size: 56, weight: .light)).foregroundStyle(accent)
                    }
                    Text("在机身「连接至智能设备」中开启 Wi-Fi，再到 iPhone 设置加入相机热点。")
                        .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                    Divider().padding(.vertical, 4)
                    HStack {
                        Label(wifi.available ? "已连接 Wi-Fi" : "等待 Wi-Fi",
                              systemImage: wifi.available ? "wifi" : "wifi.slash")
                        Spacer()
                        Label(gallery.photoAccessLabel, systemImage: "photo.badge.plus")
                    }.font(.footnote.weight(.medium))
                    if gallery.needsPhotoSettings { photoSettings }
                }
                .padding(20)
                .background(LinearGradient(colors: [Color(white: 0.16), Color(white: 0.08)],
                                           startPoint: .topLeading, endPoint: .bottomTrailing),
                            in: RoundedRectangle(cornerRadius: 22))
                .overlay(RoundedRectangle(cornerRadius: 22).stroke(.white.opacity(0.10)))
                discoverHotspot
                if !gallery.busy { statusNote }
                #if ZLINK_HOTSPOT
                Button {
                    editing = false
                    setup = true
                } label: {
                    Label(joining ? "正在加入相机网络…" : "加入相机 Wi-Fi 并连接", systemImage: "wifi")
                }
                .disabled(joining || gallery.busy)
                .sheet(isPresented: $setup, onDismiss: { password = "" }) {
                    hotspotSetup
                }
                #endif
                VStack(alignment: .leading, spacing: 10) {
                    Text("手动连接").font(.headline)
                    connection
                    Text("同一路由器下，请填写相机显示的 IP 地址。")
                        .font(.footnote).foregroundStyle(.secondary)
                }.padding(.top, 4)
                Divider()
                Label("只读取相机文件，保存时仅请求添加照片的权限。", systemImage: "lock.shield")
                    .font(.footnote).foregroundStyle(.secondary)
            }.padding(.vertical, 12)
        }.scrollDismissesKeyboard(.interactively)
    }

    private var discoverHotspot: some View {
        Button {
            editing = false
            guard let current = wifi.gateway else {
                gallery.note = "未找到唯一的 Wi-Fi 网关。请先加入相机热点，或手动输入相机 IP。"
                return
            }
            proposedIP = current
            confirmHotspot = true
        } label: {
            Label("自动识别热点", systemImage: "wifi")
                .font(.headline).frame(maxWidth: .infinity).frame(minHeight: 38)
        }
        .buttonStyle(.borderedProminent).foregroundStyle(.black)
        .disabled(connecting)
        .confirmationDialog("已直连相机热点？将连接 Wi-Fi 网关 \(proposedIP) 并核对尼康设备信息。家庭网络请手动输入相机 IP。",
                            isPresented: $confirmHotspot, titleVisibility: .visible) {
            Button("识别并连接") {
                guard phase == .active, !connecting, wifi.gateway == proposedIP else {
                    gallery.note = "网络状态已变化，请重新识别"
                    return
                }
                filter = .all
                gallery.connect(proposedIP, hotspot: true)
            }
            Button("取消", role: .cancel) {}
        }
    }

    private var connecting: Bool {
        #if ZLINK_HOTSPOT
        return joining || gallery.busy
        #else
        return gallery.busy
        #endif
    }

    private var connection: some View {
        HStack {
            TextField("相机 IP", text: $address)
                .keyboardType(.decimalPad).focused($editing).textFieldStyle(.roundedBorder)
                .font(.body.monospacedDigit()).accessibilityLabel("相机 IP 地址")
            Button("连接相机") {
                editing = false
                filter = .all
                gallery.connect(address)
            }.buttonStyle(.bordered).controlSize(.large)
        }.disabled(connecting)
    }

    private var queueControls: some View {
        HStack {
            Button(gallery.unfinished > 0 ? "继续上次 · \(gallery.unfinished) 张" : "任务记录损坏") {
                confirmResume = true
            }.disabled(gallery.unfinished < 1)
            Spacer()
            Button("清除任务") { confirmDiscard = true }
        }.font(.footnote).padding(10).background(.thinMaterial, in: RoundedRectangle(cornerRadius: 10))
    }

    private var tools: some View {
        VStack(spacing: 4) {
            Picker("照片格式", selection: $filter) {
                ForEach(PhotoFilter.allCases, id: \.self) { scope in
                    Text(scope.rawValue).tag(scope)
                }
            }.pickerStyle(.segmented).disabled(gallery.busy)
            selectionTools
        }
    }

    private var selectionTools: some View {
        HStack {
            Button {
                gallery.toggleAuto()
            } label: {
                Label(gallery.automatic ? "停止自动" : "自动传 JPG",
                      systemImage: gallery.automatic ? "pause.fill" : "bolt.fill")
            }
            Spacer()
            if !gallery.selection.isEmpty {
                Button("清空选择") { gallery.selection.removeAll() }
            }
            Button(allSelected ? "取消全选" : "全选当前") {
                if allSelected { gallery.selection.subtract(visibleIDs) }
                else { gallery.selection.formUnion(visibleIDs) }
            }.disabled(visibleIDs.isEmpty)
        }.font(.footnote).frame(minHeight: 34).disabled(gallery.busy)
    }

    private func toggle(_ photo: Photo) {
        if gallery.selection.contains(photo.id) { gallery.selection.remove(photo.id) }
        else { gallery.selection.insert(photo.id) }
    }
    private func tile(_ photo: Photo) -> some View {
        let selected = gallery.selection.contains(photo.id)
        return VStack(alignment: .leading, spacing: 6) {
            Color(white: 0.16).aspectRatio(1.5, contentMode: .fit)
                .overlay {
                    Thumbnail(gallery: gallery, photo: photo)
                }
                .overlay(alignment: .topLeading) {
                    Text(photo.raw ? "NEF" : "JPEG").font(.caption2.bold()).padding(.horizontal, 6)
                        .padding(.vertical, 3).background(.black.opacity(0.7), in: Capsule()).padding(7)
                }
                .overlay(alignment: .topTrailing) {
                    Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(selected ? accent : .white).shadow(radius: 2).padding(8)
                }
            Text(photo.name).lineLimit(1).font(.caption.bold()).padding(.horizontal, 8)
            Text(gallery.saved.contains(photo.tag) ? "已导入" :
                 ByteCountFormatter.string(fromByteCount: Int64(photo.size), countStyle: .file))
                .font(.caption2).foregroundStyle(.secondary)
                .padding(.horizontal, 8).padding(.bottom, 8)
        }
            .background(Color(white: 0.10))
            .clipShape(RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(selected ? accent : .clear, lineWidth: 2))
            .contentShape(Rectangle())
            .gesture(LongPressGesture().exclusively(before: TapGesture()).onEnded { action in
                switch action {
                case .first: gallery.show(photo)
                case .second: toggle(photo)
                }
            })
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isButton)
            .accessibilityValue(selected ? "已选择" : "未选择")
            .accessibilityAction { toggle(photo) }
            .accessibilityAction(named: "预览") { gallery.show(photo) }
    }
}


private struct Thumbnail: View {
    let gallery: Gallery
    let photo: Photo
    @State private var image: UIImage?
    var body: some View {
        ZStack {
            if let image { Image(uiImage: image).resizable().scaledToFit() }
            else { Image(systemName: "photo").foregroundStyle(.secondary) }
        }
        .task(id: photo.tag) {
            image = nil
            let loaded = await gallery.thumbnail(photo)
            if !Task.isCancelled { image = loaded }
        }
        .onDisappear { image = nil }
    }
}
