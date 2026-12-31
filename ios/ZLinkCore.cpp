#include "ZLinkCore.h"
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#ifdef _WIN32
#    ifndef NOMINMAX
#        define NOMINMAX
#    endif
#    include <winsock2.h>
#    include <ws2tcpip.h>
using Socket             = SOCKET;
constexpr Socket invalid = INVALID_SOCKET;
#else
#    include <arpa/inet.h>
#    include <fcntl.h>
#    include <sys/socket.h>
#    include <sys/select.h>
#    include <unistd.h>
#    include <cerrno>
using Socket             = int;
constexpr Socket invalid = -1;
#endif

namespace {
using Bytes = std::vector<uint8_t>;
using std::string;
constexpr uint32_t maxSize   = 512U << 20;
constexpr uint32_t blockSize = 2U << 20;
void               require(bool ok, const char* s = "PTP/IP 数据格式错误")
{
    if (!ok) throw std::runtime_error(s);
}
struct NetworkFailure : std::runtime_error
{
    using std::runtime_error::runtime_error;
};
void network(bool ok, const char* message)
{
    if (!ok) throw NetworkFailure(message);
}
struct Reply : std::runtime_error
{
    uint16_t code;
    Reply(uint16_t op, uint16_t rc)
        : std::runtime_error(message(op, rc))
        , code(rc)
    {}
    static string message(int op, int rc)
    {
        char s[80];
        std::snprintf(s, sizeof(s), "PTP 0x%04X / 0x%04X", op, rc);
        switch (rc) {
            case 0x200f: return string(s) + " 访问被拒，请检查配对和相机模式";
            case 0x2013: return string(s) + " 存储卡不可用，请检查机身提示";
            case 0x2019: return string(s) + " 相机正忙，请稍后再试";
            case 0x201e: return string(s) + " 会话已被占用，请断开其他传图应用";
            default: return s;
        }
    }
};
struct HandshakeFailure : std::runtime_error
{
    uint32_t reason;
    explicit HandshakeFailure(uint32_t code)
        : std::runtime_error(code == 1 ? "相机拒绝连接，请在机身确认配对或连接模式" :
                             code == 2 ? "相机正忙，请退出其他传图应用后重试" : "相机握手失败，请检查机身提示")
        , reason(code)
    {}
};
void put(Bytes& b, uint32_t x, int n = 4)
{
    for (int i = 0; i < n; i++) b.push_back(uint8_t(x >> (8 * i)));
}
struct Reader
{
    const Bytes& b;
    size_t       at = 0;
    uint32_t     read(int n = 4)
    {
        require(at <= b.size() && b.size() - at >= size_t(n));
        uint32_t v = 0;
        for (int i = 0; i < n; i++) v |= uint32_t(b[at++]) << (8 * i);
        return v;
    }
    string text()
    {
        string   s;
        unsigned n = read(1);
        for (unsigned i = 0; i < n; i++) {
            auto ch = read(2);
            if (ch) s.push_back((ch >= 32 && ch < 127) ? char(ch) : '?');
        }
        return s;
    }
};
void closeSocket(Socket s)
{
    if (s == invalid) return;
#ifdef _WIN32
    closesocket(s);
#else
    close(s);
#endif
}
void timeout(Socket s, int seconds)
{
#ifdef _WIN32
    DWORD t = seconds * 1000;
#else
    timeval t{seconds, 0};
#endif
    for (auto setting : {SO_RCVTIMEO, SO_SNDTIMEO}) require(setsockopt(s, SOL_SOCKET, setting, reinterpret_cast<const char*>(&t), sizeof(t)) == 0);
}
Socket dial(const char* ip, uint16_t port)
{
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port   = htons(port);
    require(inet_pton(AF_INET, ip, &addr.sin_addr) == 1, "请输入相机的 IPv4 地址");
    uint32_t a = ntohl(addr.sin_addr.s_addr);
    require((a >> 24) == 10 || (a >> 16) == 0xc0a8 || (a >> 20) == 0xac1 || (a >> 16) == 0xa9fe || a == 0x7f000001, "仅支持本地网络");
    Socket s = socket(AF_INET, SOCK_STREAM, 0);
    require(s != invalid, "无法创建 TCP 连接");
    try {
#ifdef _WIN32
        u_long mode = 1;
        require(ioctlsocket(s, FIONBIO, &mode) == 0);
#else
        require(s < FD_SETSIZE && fcntl(s, F_SETFL, O_NONBLOCK) == 0);
#    ifdef __APPLE__
        int yes = 1;
        require(setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &yes, sizeof(yes)) == 0);
        addr.sin_len = sizeof(addr);
#    endif
#endif
        if (connect(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
            const char* hint = "相机未响应，请检查本地网络权限、Wi-Fi 和相机地址";
#ifdef _WIN32
            network(WSAGetLastError() == WSAEWOULDBLOCK, hint);
            int len = sizeof(int);
#else
            network(errno == EINPROGRESS, hint);
            socklen_t len = sizeof(int);
#endif
            fd_set wr, err;
            FD_ZERO(&wr);
            FD_SET(s, &wr);
            err = wr;
            timeval t{8, 0};
            network(select(int(s) + 1, nullptr, &wr, &err, &t) > 0, hint);
            int code = 0;
            network(getsockopt(s, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&code), &len) == 0 && !code, hint);
        }
#ifdef _WIN32
        mode = 0;
        require(ioctlsocket(s, FIONBIO, &mode) == 0);
#else
        require(fcntl(s, F_SETFL, 0) == 0);
#endif
        timeout(s, 20);
        return s;
    }
    catch (...) {
        closeSocket(s);
        throw;
    }
}

void sendFrame(Socket s, uint32_t kind, const Bytes& payload)
{
    Bytes b;
    put(b, uint32_t(payload.size() + 8));
    put(b, kind);
    b.insert(b.end(), payload.begin(), payload.end());
    size_t pos = 0;
    while (pos < b.size()) {
        auto n = send(s, reinterpret_cast<const char*>(b.data() + pos), int(b.size() - pos), 0);
        network(n > 0, "连接已断开，请重新连接");
        pos += n;
    }
}
Bytes receive(Socket s, uint32_t count)
{
    Bytes    out(count);
    uint32_t done = 0;
    while (done < count) {
        auto n = recv(s, reinterpret_cast<char*>(out.data() + done), int(count - done), 0);
        network(n > 0, "相机断开或超时，请重新连接");
        done += uint32_t(n);
    }
    return out;
}
struct Frame
{
    uint32_t kind, left;
};
Frame header(Socket s)
{
    for (;;) {
        auto   b = receive(s, 8);
        Reader r{b};
        auto   n = r.read(), kind = r.read();
        require(n >= 8 && n <= maxSize + 12);
        if (kind != 13 || n != 8) return {kind, n - 8};
        sendFrame(s, 14, {});
    }
}
Bytes ack(Socket s, uint32_t kind)
{
    auto f = header(s);
    if (f.kind == 5 && f.left == 4) throw HandshakeFailure(Reader{receive(s, 4)}.read());
    require(f.kind == kind && f.left <= 65536, "相机拒绝握手，请退出其他传图应用");
    return receive(s, f.left);
}
void events(Socket s)
{
    try {
        for (;;) {
            auto f = header(s);
            require(f.left <= 65536);
            receive(s, f.left);
        }
    }
    catch (...) {
    }
}
std::vector<uint32_t> list(const Bytes& b)
{
    Reader r{b};
    auto   n = r.read();
    require(n <= 500000 && b.size() == 4 + n * 4);
    std::vector<uint32_t> ids;
    while (n--) ids.push_back(r.read());
    return ids;
}
struct Photo
{
    string   name, key;
    uint32_t size;
};
void writeAll(FILE* file, const Bytes& b)
{
    require(fwrite(b.data(), 1, b.size(), file) == b.size() && fflush(file) == 0, "写入缓存失败，请检查剩余空间");
}
}  // namespace

struct ZLCamera
{
    Socket                cmd = invalid, evt = invalid;
    std::thread           monitor;
    uint32_t              tx = 0, openTx = 0, initFailure = 0;
    string                model, serial, error;
    std::vector<uint32_t> ids;
    Bytes                 thumb;
    Photo                 item{};
    ZLProgress            progress = nullptr;
    void*                 context = nullptr;
    uint32_t              base = 0, length = 0;
    bool                  partial = true;
    bool                  recovery = false, pending = false, requireNikon = false;
    int                   reconnects = 0;
    string                host;
    uint16_t              operation = 0, response = 0;
    const char*           outcome = "未连接";
    char                  report[160]{};
    uint16_t              port = 0;
    Bytes                 client;
    static bool usableSerial(const string& value)
    {
        // Reader::text substitutes '?' for characters it cannot represent.
        return value.find_first_not_of(' ') != string::npos && value.find('?') == string::npos;
    }
    template<typename F> int execute(F operation, bool connecting = false)
    {
        return guard([&] {
            const auto expectedModel = model, expectedSerial = serial;
            for (int attempt = 0;; ++attempt) {
                try {
                    if (attempt || connecting) {
                        if (attempt) {
                            ++reconnects;
                            std::this_thread::sleep_for(std::chrono::milliseconds(750 * attempt));
                        }
                        open(host.c_str(), port, client.data());
                        if (!connecting)
                            require(model == expectedModel && serial == expectedSerial,
                                    "重连后相机身份变化，已停止传输");
                    }
                    return operation();
                }
                catch (const NetworkFailure&) {
                    stop();
                    if (!recovery || attempt >= 2 || (!connecting && !usableSerial(expectedSerial))) throw;
                }
            }
        });
    }
    void                  stop()
    {
        if (evt != invalid) shutdown(evt, 2);
        if (monitor.joinable()) monitor.join();
        closeSocket(evt);
        closeSocket(cmd);
        evt = cmd = invalid;
    }
    ~ZLCamera()
    {
        if (cmd != invalid) {
            try {
                timeout(cmd, 1);
                call(0x1003);
            }
            catch (...) {
            }
        }
        stop();
    }
    template<typename F> int guard(F fn)
    {
        error.clear();
        response = 0;
        initFailure = 0;
        try {
            int result = fn();
            outcome = "完成";
            return result;
        }
        catch (const HandshakeFailure& e) {
            stop();
            initFailure = e.reason;
            outcome = "握手被拒";
            error = e.what();
        }
        catch (const Reply& e) {
            // A rejected OpenSession never belongs to this client. Do not send CloseSession.
            if (operation == 0x1002) stop();
            response = e.code;
            outcome = "相机拒绝";
            error = e.what();
        }
        catch (const NetworkFailure& e) {
            stop();
            outcome = "网络中断";
            error = e.what();
        }
        catch (const std::exception& e) {
            stop();
            outcome = "会话或文件异常";
            error = e.what();
        }
        catch (...) {
            stop();
            outcome = "未知异常";
            error = "连接失败";
        }
        return -1;
    }
    Bytes call(uint16_t op, std::initializer_list<uint32_t> args = {}, uint32_t limit = 8U << 20, FILE* out = nullptr)
    {
        operation = op;
        require(cmd != invalid, "请先连接相机");
        for (int attempt = 0;; attempt++) {
            try {
                Bytes req;
                put(req, 1);
                put(req, op, 2);
                tx = op == 0x1002 ? openTx : tx + 1;
                put(req, tx);
                for (auto v : args) put(req, v);
                sendFrame(cmd, 6, req);
                Bytes    data;
                bool     started = false, ended = false;
                uint32_t total = 0, done = 0;
                for (;;) {
                    auto f = header(cmd);
                    if (f.kind == 7) {
                        require(f.left >= 6 && f.left <= 26);
                        auto   b = receive(cmd, f.left);
                        Reader r{b};
                        auto   code = r.read(2);
                        require(r.read() == tx, "响应序号不匹配");
                        if (code != 0x2001) throw Reply(op, uint16_t(code));
                        require(!started || (ended && done == total), "文件传输不完整");
                        if (out) require(done == limit, "原图大小不一致");
                        return data;
                    }
                    if (f.kind == 9) {
                        require(!started && f.left == 12);
                        auto   b = receive(cmd, 12);
                        Reader r{b};
                        require(r.read() == tx);
                        total = r.read();
                        require(!r.read() && total <= limit, "数据长度超限");
                        if (!out) data.reserve(total);
                        started = true;
                        continue;
                    }
                    require(started && !ended && (f.kind == 10 || f.kind == 12) && f.left >= 4);
                    require(Reader{receive(cmd, 4)}.read() == tx);
                    f.left -= 4;
                    require(f.left <= total - done);
                    while (f.left) {
                        auto count = std::min(f.left, 131072U);
                        auto part  = receive(cmd, count);
                        if (out)
                            writeAll(out, part);
                        else
                            data.insert(data.end(), part.begin(), part.end());
                        done += count;
                        if (progress && length && (op == 0x1009 || op == 0x101b))
                            progress(context, base + done, length);
                        f.left -= count;
                    }
                    ended = f.kind == 12;
                }
            }
            catch (const Reply& e) {
                if (e.code != 0x2019 || attempt >= 2 || (out && ftell(out) != 0)) throw;
                std::this_thread::sleep_for(std::chrono::milliseconds(350));
            }
        }
    }
    void open(const char* ip, uint16_t port, const uint8_t* guid)
    {
        stop();
        operation = 0;
        tx      = 0;
        partial = true;

        cmd = dial(ip, port);
        Bytes b(guid, guid + 16);
        for (auto ch : u"ZLink iOS") put(b, ch, 2);
        put(b, 65536);
        sendFrame(cmd, 1, b);
        auto init = ack(cmd, 2);
        require(init.size() >= 4);
        init.resize(4);
        evt = dial(ip, port);
        sendFrame(evt, 3, init);
        ack(evt, 4);
        // Leave the event socket open during long idle periods.
        timeout(evt, 0);
        monitor = std::thread(events, evt);
        openTx = 0;
        try {
            call(0x1002, {1});
        }
        catch (const Reply& e) {
            if (e.code != 0x2004) throw;
            openTx = 1;
            call(0x1002, {1});
        }
        auto   device = call(0x1001);
        Reader r{device, 8};
        r.text();
        r.read(2);
        for (int i = 0; i < 5; i++) {
            auto n = r.read();
            require(n <= 65536);
            r.at += 2 * n;
        }
        auto vendor = r.text();
        if (requireNikon) {
            for (auto& ch : vendor)
                if (ch >= 'a' && ch <= 'z') ch -= 32;
            auto first = vendor.find_first_not_of(' ');
            if (first != string::npos) vendor = vendor.substr(first, vendor.find_last_not_of(' ') - first + 1);
            require(vendor == "NIKON" || vendor == "NIKON CORPORATION",
                    "未识别到尼康相机，请核对热点或手动输入相机地址");
        }
        model = r.text();
        model += " " + r.text();
        serial = r.at < device.size() ? r.text() : "";
    }
    int refresh()
    {
        std::vector<uint32_t> handles;
        auto                  cards = list(call(0x1004));
        require(cards.size() <= 16);
        for (auto card : cards)
            if (card & 65535) {
                auto page = list(call(0x1007, {card, 0, 0}));
                require(page.size() + handles.size() <= 500000);
                handles.insert(handles.end(), page.begin(), page.end());
            }
        ids = std::move(handles);
        return int(ids.size());
    }
    Photo info(uint32_t id)
    {
        auto   b = call(0x1008, {id});
        Reader r{b};
        auto   store = r.read(), fmt = r.read(2);
        r.read(2);
        auto size   = r.read();
        r.at        = 38;
        auto parent = r.read();
        r.at        = 52;
        auto name = r.text(), date = r.at < b.size() ? r.text() : "";
        auto pos = name.rfind('.');
        pending = !size && fmt == 0x3801;
        if (!size || size > maxSize || fmt == 0x3001 || pos == string::npos || !pos || pos > 100 || name.substr(0, pos).find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-") != string::npos) return {};
        auto ext = name.substr(pos);
        for (auto& ch : ext)
            if (ch >= 'a' && ch <= 'z') ch -= 32;
        if (ext != ".JPG" && ext != ".JPEG" && ext != ".NEF") return {};
        auto key = model + "|" + serial + "|" + std::to_string(store) + "|" + std::to_string(parent) + "|" + name + "|" + date + "|" + std::to_string(size);
        return {name, key, size};
    }
    // Only committed chunks survive a disconnect. Recheck both ends before appending.
    int download(uint32_t id, const char* key, const char* path)
    {
        length = 0;
        auto p = info(id);
        require(p.size && p.key == key, "文件已变化，请刷新后重试");
        auto closeFile = +[](FILE* f) { std::fclose(f); };
        using File = std::unique_ptr<FILE, decltype(closeFile)>;
        auto openFile = [&](const char* mode) {
            File file(fopen(path, mode), closeFile);
            require(file != nullptr, "无法打开照片缓存");
            return file;
        };
        if (partial && p.size > blockSize) {
            try {
                auto f = openFile("ab+");
                require(fseek(f.get(), 0, SEEK_END) == 0);
                long offset = ftell(f.get());
                require(offset >= 0);
                if (offset > 0 && offset <= long(p.size)) {
                    auto matches = [&](uint32_t start, uint32_t n) {
                        Bytes local(n);
                        require(fseek(f.get(), long(start), SEEK_SET) == 0 &&
                                fread(local.data(), 1, n, f.get()) == n, "无法读取续传缓存");
                        return call(0x101b, {id, start, n}, n) == local;
                    };
                    auto head = std::min(uint32_t(offset), 65536U);
                    auto tail = std::min(uint32_t(offset) - head, 65536U);
                    if (!matches(0, head) || (tail && !matches(uint32_t(offset) - tail, tail))) offset = 0;
                }
                if (offset == 0 || offset > long(p.size)) {
                    f.reset();
                    f      = openFile("wb");
                    offset = 0;
                }
                else
                    require(fseek(f.get(), 0, SEEK_END) == 0);
                length = p.size;
                if (progress) progress(context, uint32_t(offset), length);
                while (uint32_t(offset) < p.size) {
                    base = uint32_t(offset);
                    auto n    = std::min(blockSize, p.size - uint32_t(offset));
                    auto data = call(0x101b, {id, uint32_t(offset), n}, n);
                    require(!data.empty(), "相机返回空分块");
                    writeAll(f.get(), data);
                    offset += long(data.size());
                }
                require(fclose(f.release()) == 0, "缓存写入失败");
                return int(p.size);
            }
            catch (const Reply& e) {
                if (e.code != 0x2005 && e.code != 0x2006 && e.code != 0x201d) throw;
                partial = false;
            }
        }
        // A full transfer is never a resumable chunk until the final response is OK.
        string waiting = string(path) + ".receiving";
        try {
            File f(fopen(waiting.c_str(), "wb"), closeFile);
            require(f != nullptr, "无法打开照片缓存");
            base = 0;
            length = p.size;
            if (progress) progress(context, 0, length);
            call(0x1009, {id}, p.size, f.get());
            require(fclose(f.release()) == 0, "缓存写入失败");
            std::remove(path);
            require(std::rename(waiting.c_str(), path) == 0, "无法完成缓存写入");
            return int(p.size);
        }
        catch (...) {
            std::remove(waiting.c_str());
            throw;
        }
    }
};

ZLCamera* zl_create()
{
#ifdef _WIN32
    WSADATA wsa;
    if (WSAStartup(MAKEWORD(2, 2), &wsa)) return nullptr;
#endif
    return new (std::nothrow) ZLCamera();
}
void zl_destroy(ZLCamera* c)
{
    delete c;
#ifdef _WIN32
    WSACleanup();
#endif
}
void zl_set_recovery(ZLCamera* c, int enabled) { c->recovery = enabled != 0; }
void zl_require_nikon(ZLCamera* c, int enabled) { c->requireNikon = enabled != 0; }
int zl_reconnects(ZLCamera* c) { return c->reconnects; }
int zl_identified(ZLCamera* c)
{
    return c->cmd != invalid && ZLCamera::usableSerial(c->serial);
}
int zl_connected(ZLCamera* c) { return c->cmd != invalid; }
const char* zl_report(ZLCamera* c)
{
    if (c->initFailure) {
        std::snprintf(c->report, sizeof(c->report), "握手被拒 · InitFail %u · 重连 %d",
                      unsigned(c->initFailure), c->reconnects);
        return c->report;
    }
    std::snprintf(c->report, sizeof(c->report), "操作 0x%04X · 响应错误 0x%04X · 重连 %d · %s",
                  unsigned(c->operation), unsigned(c->response), c->reconnects, c->outcome);
    return c->report;
}
int zl_pending(ZLCamera* c) { return c->pending; }
int zl_connect(ZLCamera* c, const char* ip, uint16_t port, const uint8_t* guid)
{
    if (c->guard([&] {
        c->ids.clear();
        c->reconnects = 0;
        c->host = ip;
        c->port = port;
        c->client.assign(guid, guid + 16);
        return 0;
    }) < 0) return -1;
    return c->execute([] { return 0; }, true);
}
const char* zl_error(ZLCamera* c)
{
    return c->error.c_str();
}
const char* zl_model(ZLCamera* c)
{
    return c->model.c_str();
}
int zl_refresh(ZLCamera* c)
{
    return c->execute([&] { return c->refresh(); });
}
uint32_t zl_handle(ZLCamera* c, int index)
{
    return index >= 0 && size_t(index) < c->ids.size() ? c->ids[index] : 0;
}
int zl_info(ZLCamera* c, uint32_t id)
{
    return c->execute([&] {
        c->pending = false;
        try {
            c->item = c->info(id);
        }
        catch (const Reply& e) {
            if (e.code != 0x2009 && e.code != 0x2019) throw;
            c->pending = true;
            c->item = {};
        }
        return int(c->item.size);
    });
}
const char* zl_name(ZLCamera* c)
{
    return c->item.name.c_str();
}
const char* zl_key(ZLCamera* c)
{
    return c->item.key.c_str();
}
int zl_thumb(ZLCamera* c, uint32_t id)
{
    return c->execute([&] {
        c->thumb = c->call(0x100a, {id}, 4U << 20);
        return int(c->thumb.size());
    });
}
const uint8_t* zl_bytes(ZLCamera* c)
{
    return c->thumb.data();
}
int zl_download(ZLCamera* c, uint32_t id, const char* key, const char* path)
{
    return zl_download_progress(c, id, key, path, nullptr, nullptr);
}
int zl_download_progress(ZLCamera* c, uint32_t id, const char* key, const char* path,
                         ZLProgress callback, void* context)
{
    c->progress = callback;
    c->context = context;
    int result = c->execute([&] { return c->download(id, key, path); });
    c->progress = nullptr;
    c->context = nullptr;
    return result;
}
