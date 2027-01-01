package dev.zlink;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.SocketFactory;

/** One worker thread owns requests. close() can also be called by the activity. */
final class Camera implements Closeable {
    private static final int MAX = 512 << 20;
    private volatile Socket cmd, events;
    private volatile boolean closed;
    private DataInputStream input;
    private OutputStream output;
    private int tx, openTx;
    interface Progress { void received(int position, int total); }
    private Progress progress;
    private int base, length;
    private final Map<Photo, byte[]> thumbnails = new LinkedHashMap<>(32, .75f, true);
    private int thumbBytes;
    private final byte[] block = new byte[65536];
    String model;
    final boolean hotspot;
    Camera() { this(false); }
    Camera(boolean hotspot) { this.hotspot=hotspot; }
    String targetAddress() { return address; }

    // Only use the single IPv4 gateway reported by the selected Wi-Fi network.
    static String hotspotAddress(Collection<String> gateways) {
        Set<String> unique=new HashSet<>(gateways);
        if(unique.size()!=1) return null;
        String ip=unique.iterator().next();
        String[] parts=ip.split("\\.",-1);
        if(parts.length!=4) return null;
        for(String part:parts)
            if(!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part)>255) return null;
        int a=Integer.parseInt(parts[0]), b=Integer.parseInt(parts[1]);
        return a==10 || (a==172 && b>=16 && b<=31) || (a==192 && b==168) || (a==169 && b==254) ? ip : null;
    }

    // Only retry broken transports. A PTP refusal, corrupt frame or disk error ends the job.
    interface Attempt<T> { T run() throws IOException; }
    interface Reconnect { SocketFactory network(int attempt) throws IOException; }
    private String address, serial = "";
    private int port;
    private UUID client;
    private volatile boolean retired;
    private volatile String stage = "未连接";
    private volatile int lastOp;
    private volatile int reconnects;
    private volatile long wireBytes, committedChunks, partialResumes, busyRetries;
    private volatile int thumbHits, thumbRequests, thumbFailures;
    private volatile int linkChecks, linkBusy, linkLosses;
    private volatile boolean lostDuringCheck;
    String metrics() {
        return String.format(Locale.ROOT,
            "缩略图 · 内存命中 %d · 请求 %d · 不可用 %d\n原图及校验读取 %.2f MB · 已核对分块 %d · 续传 %d\n忙碌重试 %d · 整文件回退 %d\n连接检查 %d · 相机忙 %d · 连接中断 %d",
            thumbHits,thumbRequests,thumbFailures,wireBytes/1e6,committedChunks,partialResumes,
            busyRetries,partial?0:1,linkChecks,linkBusy,linkLosses);
    }
    void saving() { stage = "写入相册"; }
    // Only predefined hints may be included in a copied report. Exception
    // messages can contain file paths, Wi-Fi addresses and camera identifiers.
    static String advice(Throwable failure) {
        if(failure instanceof HandshakeFailure)
            return ((HandshakeFailure)failure).reason==2 ? "退出其他传图应用，等待机身空闲后再连接" :
                "检查机身配对提示及 Wi-Fi 连接模式";
        if(failure instanceof Refused) {
            switch(((Refused)failure).code) {
                case 0x2019: return "等待写卡完成后再操作";
                case 0x201e: return "先断开其他传图应用的相机会话";
                case 0x2009: return "重新读取相机目录后再选片";
                case 0x2013: return "确认存储卡已插好且相机能读取照片";
                default: return "查看相机屏幕提示，核对连接模式";
            }
        }
        if(failure instanceof NoRouteToHostException || failure instanceof ConnectException)
            return "保留相机 Wi-Fi 连接，核对地址并关闭双 Wi-Fi";
        if(transport(failure)) return "唤醒相机并重新连接，手动批次可尝试继续上次";
        if(failure instanceof SecurityException) return "检查系统网络或媒体权限";
        return "记录以下诊断信息，核对操作阶段及相机提示";
    }
    String report(Throwable failure) {
        String reason = failure==null ? "OK" : failure.getClass().getSimpleName();
        if (failure instanceof HandshakeFailure)
            reason += " InitFail " + Integer.toUnsignedString(((HandshakeFailure)failure).reason);
        if (failure instanceof Refused)
            reason += String.format(Locale.ROOT," 0x%04X",((Refused)failure).code);
        return String.format(Locale.ROOT,"阶段 %s · 操作 0x%04X · 重连 %d · %s",
            stage,lastOp,reconnects,reason);
    }
    private static boolean transport(Throwable e) {
        return e instanceof EOFException || e instanceof SocketException || e instanceof SocketTimeoutException;
    }
    private static boolean usableSerial(String value) {
        return !value.trim().isEmpty() && value.indexOf('?')<0 && value.indexOf('\uFFFD')<0;
    }

    // Run only on the PTP worker. Ask for storage IDs once, never enumerate
    // photos, advance the cursor, or open a new connection from an idle timer.
    boolean checkLink() throws IOException {
        if(retired) throw new InterruptedIOException("连接已取消");
        if(lostDuringCheck) throw new SocketException("请恢复连接");
        Socket socket=cmd;
        linkChecks++;
        try {
            int timeout=socket.getSoTimeout();
            socket.setSoTimeout(3500);
            try {
                ByteArrayOutputStream ids=new ByteArrayOutputStream(68);
                request(0x1004,new int[0],ids,68);
                array(ByteBuffer.wrap(ids.toByteArray()).order(ByteOrder.LITTLE_ENDIAN));
                return true;
            } catch(Refused e) {
                if(e.code!=0x2019) throw e;
                linkBusy++;
                return false; // A busy response confirms that the session is alive.
            } finally {
                if(!closed) socket.setSoTimeout(timeout);
            }
        } catch(IOException e) {
            if(transport(e) && !retired) {
                lostDuringCheck=true;
                linkLosses++;
                drop();
            }
            throw e;
        }
    }
    boolean canRestoreLink() {
        return !retired && lostDuringCheck && usableSerial(serial);
    }
    // On the last retry let Android finish assigning a Wi-Fi route. No camera
    // handshake is sent while there is no route. Never retry an ambiguous route.
    private SocketFactory resolve(Reconnect routes, int attempt) throws IOException {
        for(int wait=0;;wait++) {
            if(retired || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("连接已取消");
            try { return routes.network(attempt); }
            catch(NoRouteToHostException missing) {
                if(attempt!=2 || wait>=6) throw missing;
                stage="等待 Wi-Fi 路由";
                try { Thread.sleep(500); }
                catch(InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("连接已取消");
                }
            }
        }
    }
    <T> T recover(Reconnect retry, Attempt<T> job) throws IOException {
        final String deviceModel = model, deviceSerial = serial;
        final int[] original = handles;
        final int position = cursor;
        final String host = address;
        final int remotePort = port;
        final UUID uuid = client;
        for(int attempt=0;;attempt++) {
            if(retired || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已结束");
            try {
                // Only an explicit operation may replace the failed idle socket.
                if(attempt==0 && lostDuringCheck) throw new SocketException("请恢复连接");
                if(attempt>0) {
                    stage="重新连接";
                    reconnects++;
                    try { Thread.sleep(attempt*750L); }
                    catch(InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("操作已停止");
                    }
                    SocketFactory factory=resolve(retry,attempt);
                    if(retired) throw new InterruptedIOException("操作已结束");
                    closed=false;
                    open(factory,host,remotePort,uuid,deviceModel,deviceSerial);
                    lostDuringCheck=false;
                    handles=original;
                    cursor=position;
                }
                return job.run();
            } catch(IOException e) {
                if(attempt>=2 || !transport(e) || retired || !usableSerial(deviceSerial)) throw e;
                drop();
            }
        }
    }

    int[] handles;
    int cursor;

    static final class Refused extends IOException {
        final int code;
        Refused(int op, int code) {
            super(String.format(Locale.ROOT, "%s (0x%04X / 0x%04X)", hint(code), op, code));
            this.code = code;
        }
    }

    private static String hint(int code) {
        switch(code) {
            case 0x200f: return "访问被拒，请检查配对和相机模式";
            case 0x2013: return "存储卡不可用，请检查相机提示";
            case 0x2019: return "相机正忙，请稍后再试";
            case 0x201e: return "会话已被占用，请断开其他传图应用";
            default: return "相机拒绝操作";
        }
    }
    static final class HandshakeFailure extends IOException {
        final int reason;
        HandshakeFailure(int reason) {
            super(reason==1 ? "相机拒绝连接，请在机身确认配对或连接模式" :
                  reason==2 ? "相机正忙，请退出其他传图应用后重试" : "相机握手失败，请检查机身提示");
            this.reason=reason;
        }
    }

    enum Format {
        ALL("全部"), JPEG("JPEG"), NEF("NEF");
        final String label;
        Format(String label) { this.label=label; }
        boolean includes(Photo photo) { return this==ALL || (photo.raw() ? this==NEF : this==JPEG); }
        List<Photo> filter(Collection<Photo> source) {
            List<Photo> shown=new ArrayList<>();
            for(Photo photo:source) if(includes(photo)) shown.add(photo);
            return shown;
        }
    }

    static final class Photo {
        final String name, date;
        final int id, size, storage, parent;
        Photo(int id, ByteBuffer bytes) throws IOException {
            if(bytes.remaining()<53) throw new IOException("相机文件信息不完整");
            this.id = id;
            storage = bytes.getInt(0);
            size = bytes.getInt(8);
            parent = bytes.getInt(38);
            bytes.position(52);
            name = string(bytes);
            date = bytes.hasRemaining() ? string(bytes) : "";
        }
        String key() {
            return storage + "/" + parent + "/" + name + "/" + size + "/" + date;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Photo)) return false;
            Photo p = (Photo)other;
            return id == p.id && key().equals(p.key());
        }
        @Override public int hashCode() { return id; }
        boolean supported() { return name.matches("(?i)[a-z0-9_-]{1,100}\\.(jpe?g|nef)"); }
        boolean valid() { return size>0 && size<=MAX && supported(); }
        boolean raw() { return name.toLowerCase(Locale.ROOT).endsWith(".nef"); }
    }

    // A retry reports absolute position within this file. Only confirmed or skipped
    // files advance completed bytes. A last frame alone cannot complete a batch.
    static final class BatchMeter {
        final long total;
        private long completed;
        BatchMeter(Collection<Photo> photos) {
            long sum=0;
            for (Photo photo:photos) sum+=photo.size;
            total=sum;
        }
        void finish(Photo photo) { completed+=photo.size; }
        int permille(int position) {
            if(total==0 || completed>=total) return 1000;
            return (int)Math.min(999, (completed+position)*1000L/total);
        }
    }

    // Only the object handle and a digest of the camera/file identity leave memory.
    static final class Batch {
        private final LinkedHashMap<Integer,String> entries = new LinkedHashMap<>();
        static final class Mismatch extends IOException {
            Mismatch() { super("机身或照片信息不匹配，请检查原相机和存储卡"); }
        }
        private static String tag(Camera camera, Photo photo) {
            try {
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(camera.cacheIdentity(photo).getBytes(StandardCharsets.UTF_8));
                return Base64.getEncoder().encodeToString(digest);
            } catch(java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
        }
        static Batch start(Camera c, Collection<Photo> photos) {
            Batch batch = new Batch();
            if (usableSerial(c.serial)) {
                for (Photo photo:photos) batch.entries.put(photo.id,tag(c,photo));
            }
            return batch;
        }
        int size() { return entries.size(); }
        String encode() {
            StringBuilder result = new StringBuilder();
            for(Map.Entry<Integer,String> entry:entries.entrySet())
                result.append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
            return result.toString();
        }
        static Batch read(String text, int done) throws Mismatch {
            Batch batch = new Batch();
            if (text.isEmpty() && done==0) return batch;
            String[] lines = text.split("\n");
            if (done<0 || done>lines.length || lines.length>500000) throw new Mismatch();
            try {
                for(int i=done;i<lines.length;i++) {
                    int split=lines[i].indexOf(':');
                    if(split<1 || lines[i].length()!=split+45) throw new Mismatch();
                    int id=Integer.parseInt(lines[i].substring(0,split));
                    if(batch.entries.put(id,lines[i].substring(split+1))!=null) throw new Mismatch();
                }
            } catch(NumberFormatException e) { throw new Mismatch(); }
            return batch;
        }
        interface Verification { boolean proceed(int checked, int total); }
        List<Photo> restore(Camera c, Reconnect retry, Verification verification) throws IOException {
            if(!usableSerial(c.serial) || entries.isEmpty()) throw new Mismatch();
            Set<Integer> now=c.recover(retry,c::baseline);
            List<Photo> result = new ArrayList<>();
            for(Map.Entry<Integer,String> entry:entries.entrySet()) {
                if(!verification.proceed(result.size(),entries.size())) throw new java.util.concurrent.CancellationException();
                int id=entry.getKey();
                if(!now.contains(id)) throw new Mismatch();
                Photo photo=c.recover(retry,()->c.lookup(id));
                if(photo==null || !entry.getValue().equals(tag(c,photo))) throw new Mismatch();
                result.add(photo);
            }
            return result;
        }
    }

    private static ByteBuffer le(int n) {
        return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
    }
    private static String string(ByteBuffer b) throws IOException {
        if(!b.hasRemaining()) throw new IOException("字符串缺失");
        int n = b.get() & 255;
        if(n*2>b.remaining()) throw new IOException("字符串长度异常");
        if (n == 0) return "";
        byte[] bytes = new byte[2 * (n - 1)];
        b.get(bytes);
        if (b.getShort() != 0) throw new IOException("字符串损坏");
        return new String(bytes, StandardCharsets.UTF_16LE);
    }
    private static void send(OutputStream out, int type, byte[] body) throws IOException {
        out.write(le(8 + body.length).putInt(body.length + 8).putInt(type).put(body).array());
        out.flush();
    }
    private static int word(DataInputStream in) throws IOException {
        return Integer.reverseBytes(in.readInt());
    }
    private static int ack(DataInputStream in,OutputStream out,int type) throws IOException {
        int n=word(in), kind=word(in);
        while(n==8 && kind==13) {
            send(out,14,new byte[0]);
            n=word(in);
            kind=word(in);
        }
        if(kind==5 && n==12) throw new HandshakeFailure(word(in));
        if (kind != type || n < (type == 2 ? 12 : 8) || n > 65536)
            throw new IOException("握手失败，请退出其他传图软件并重开相机 Wi-Fi");
        ByteBuffer buf = le(n-8);
        in.readFully(buf.array());
        return type == 2 ? buf.getInt() : 0;
    }
    private static void listen(Socket socket) {
        try {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            while (true) {
                int n = word(in), kind = word(in);
                if (n < 8 || n > 65536) return;
                in.readFully(new byte[n-8]);
                if (kind == 13) send(socket.getOutputStream(), 14, new byte[0]);
            }
        } catch (IOException ignored) { }
    }

    void connect(Reconnect routes, String ip, int port, UUID uuid) throws IOException {
        this.address=ip;
        for (int attempt=0;;attempt++) {
            if (retired) throw new InterruptedIOException();
            try {
                if(attempt>0) {
                    reconnects++;
                    try { Thread.sleep(750L*attempt); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                }
                SocketFactory route = resolve(routes,attempt);
                if(retired) throw new InterruptedIOException();
                closed=false;
                open(route,ip,port,uuid,null,null);
                return;
            } catch(IOException e) {
                if(!transport(e) || attempt>=2 || retired) throw e;
            }
        }
    }
    private void open(SocketFactory factory, String ip, int port, UUID client,
                      String previousModel, String previousSerial) throws IOException {
        try {
            this.address=ip;
            this.port=port;
            this.client=client;
            tx=0;
            lastOp=0;
            stage="TCP 连接";
            InetSocketAddress address = new InetSocketAddress(ip, port);
            cmd = factory.createSocket();
            if (closed) throw new IOException("连接已关闭");
            if(retired) { drop(); throw new InterruptedIOException(); }
            cmd.connect(address, 6500);
            stage="命令通道握手";
            cmd.setSoTimeout(20000);
            input = new DataInputStream(new BufferedInputStream(cmd.getInputStream(), 65536));
            output = cmd.getOutputStream();
            byte[] name = "ZLink Android\0".getBytes(StandardCharsets.UTF_16LE);
            send(output, 1, le(20 + name.length).putLong(client.getMostSignificantBits())
                .putLong(client.getLeastSignificantBits()).put(name).putInt(65536).array());
            int session = ack(input,output,2);
            stage="事件通道握手";
            Socket event = factory.createSocket();
            events = event;
            if (closed) throw new IOException("连接已关闭");
            event.connect(address, 6500);
            event.setSoTimeout(6500);
            send(event.getOutputStream(), 3, le(4).putInt(session).array());
            ack(new DataInputStream(event.getInputStream()),event.getOutputStream(),4);
            event.setSoTimeout(0);
            Thread thread = new Thread(() -> listen(event), "ZLink-events");
            thread.setDaemon(true);
            thread.start();
            // OpenSession normally uses transaction 0. Retry with the old ID only on InvalidTransactionID.
            openTx=0;
            try { get(0x1002,1); }
            catch(Refused e) {
                if(e.code!=0x2004) throw e;
                openTx=1;
                get(0x1002,1);
            }
            ByteBuffer dev = get(0x1001);
            if(dev.remaining()<8) throw new IOException("设备信息不完整");
            dev.position(8);
            string(dev);
            dev.getShort();
            for (int i=0; i<5; i++) {
                int count = dev.getInt();
                if (count < 0 || count > dev.remaining()/2) throw new IOException("设备信息损坏");
                dev.position(dev.position() + count*2);
            }
            String manufacturer=string(dev).trim().toUpperCase(Locale.ROOT);
            if(hotspot && !manufacturer.equals("NIKON") && !manufacturer.equals("NIKON CORPORATION"))
                throw new IOException("未识别到尼康相机，请核对热点或手动输入相机地址");
            String nextModel=string(dev)+" "+string(dev);
            String nextSerial=dev.hasRemaining()?string(dev):"";
            if(previousSerial!=null) {
                if(!nextModel.equals(previousModel) || !nextSerial.equals(previousSerial)) {
                    close();
                    throw new IOException("重连后相机身份变化，已停止传输");
                }
                // The interrupted operation owns its cursor or will request its own scan.
                return;
            }
            model=nextModel;
            serial=nextSerial;
            cursor=handlesLength(scan());
        } catch (IOException | RuntimeException e) {
            drop();
            throw e;
        }
    }

    private int handlesLength(List<Integer> ids) {
        handles = new int[ids.size()];
        for (int i=0; i<ids.size(); i++) handles[i] = ids.get(i);
        return handles.length;
    }
    private static int[] array(ByteBuffer b) throws IOException {
        if(b.remaining()<4) throw new IOException("列表不完整");
        int count = b.getInt();
        if (count < 0 || count > 500000 || b.remaining() != 4*count)
            throw new IOException("列表损坏");
        int[] a = new int[count];
        for (int i=0; i<count; i++) a[i] = b.getInt();
        return a;
    }

    private ByteBuffer get(int op, int... params) throws IOException {
        int limit = op==0x101b ? params[2] : 8 << 20;
        ByteArrayOutputStream buf = new ByteArrayOutputStream(op==0x101b ? limit : 1024);
        receive(op,params,buf,limit);
        return ByteBuffer.wrap(buf.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
    }
    private void receive(int op, int[] params, ByteArrayOutputStream buf, int limit) throws IOException {
        for (int i = 0; ; i++) {
            try {
                buf.reset();
                request(op, params, buf, limit);
                return;
            } catch (Refused e) {
                if (i >= 2 || e.code != 0x2019) throw e;
                busyRetries++;
                try { Thread.sleep(350); }
                catch (InterruptedException stop) { throw new IOException(stop); }
            }
        }
    }
    private int request(int op, int[] params, OutputStream to, int max) throws IOException {
        if (closed) throw new IOException("连接已断开，请重连");
        try {
            lastOp=op;
            switch(op) {
                case 0x1002: stage="打开会话"; break;
                case 0x1001: stage="读取机型"; break;
                case 0x1004: stage="读取存储卡"; break;
                case 0x1007: stage="读取目录"; break;
                case 0x1008: stage="读取文件信息"; break;
                case 0x100a: stage="获取缩略图"; break;
                case 0x1009: stage="下载整张"; break;
                case 0x101b: stage="下载分块"; break;
                default: stage="相机会话";
            }
            ByteBuffer body = le(10 + 4*params.length);
            tx = op==0x1002 ? openTx : tx+1;
            body.putInt(1).putShort((short)op).putInt(tx);
            for (int value : params) body.putInt(value);
            send(output, 6, body.array());
            long expected = -1;
            int received = 0;
            boolean end = false;

            while (true) {
                int total = word(input), type = word(input);
                if (total < 8 || total > MAX+12) throw new IOException("包长度无效");
                if (type == 13 && total == 8) {
                    send(output, 14, new byte[0]);
                } else if (type == 7 && total >= 14 && total <= 34) {
                    int code = Short.reverseBytes(input.readShort()) & 65535;
                    if (word(input) != tx) throw new IOException("响应错序");
                    input.readFully(block, 0, total-14);
                    if (code != 0x2001) throw new Refused(op, code);
                    if (expected >= 0 && (!end || received != expected)) throw new IOException("数据不完整");
                    return received;
                } else if (type == 9 && total == 20 && expected < 0 && word(input) == tx) {
                    expected = Long.reverseBytes(input.readLong());
                    if (expected < 0 || expected > max) throw new IOException("文件长度异常");
                } else if ((type == 10 || type == 12) && total >= 12 && !end && word(input) == tx) {
                    int left = total-12;
                    if (received + left > expected) throw new IOException("数据越界");
                    while (left > 0) {
                        int n = Math.min(left, block.length);
                        input.readFully(block, 0, n);
                        if(op==0x1009 || op==0x101b) wireBytes+=n;
                        to.write(block, 0, n);
                        left -= n;
                        received += n;
                        if (progress != null && (op == 0x1009 || op == 0x101b))
                            progress.received(base + received, length);
                    }
                    end = type == 12;
                } else throw new IOException("数据帧异常 " + type);
            }
        } catch (Refused e) { throw e; }
        catch (IOException e) { drop(); throw e; }
    }

    Photo next() throws IOException {
        try {
            return lookup(handles[cursor-1]);
        } catch (Refused e) {
            if (e.code != 0x2009) throw e;
            return null;
        } finally { cursor--; }
    }
    private Photo lookup(int id) throws IOException {
        Photo p = new Photo(id, get(0x1008, id));
        return p.valid() ? p : null;
    }

    String cacheIdentity(Photo photo) { return model+"/"+serial+"/"+photo.key(); }

    // A preview has a single owner: first the viewer, then (optionally) the album writer.
    // It never consumes the partial file of a suspended batch.
    static final class Preview implements Closeable {
        final Photo photo;
        private final File file;
        private boolean closed;
        private Preview(Photo photo, File file) {
            this.photo = photo;
            this.file = file;
        }
        File original() throws IOException {
            if (closed || !file.isFile() || file.length() != photo.size)
                throw new IOException("预览文件已失效，请重新预览");
            return file;
        }
        @Override public void close() {
            closed = true;
            file.delete();
        }
    }
    Preview preview(Photo photo, File folder, Reconnect retry, Progress listener) throws IOException {
        Preview result = new Preview(photo, File.createTempFile("preview", photo.raw()?".nef":".jpg", folder));
        try {
            recover(retry, () -> { cache(photo, result.file, listener); return null; });
            result.original();
            return result;
        } catch (IOException | RuntimeException failure) {
            result.close();
            throw failure;
        }
    }

    static final int CHUNK = 2 << 20;
    private volatile boolean partial = true;
    // One worker, one lazily allocated staging area. Never expose or append
    // bytes to the partial file until request() accepts the final response.
    private static final class Chunk extends ByteArrayOutputStream {
        Chunk() { super(CHUNK); }
        void commit(RandomAccessFile dest) throws IOException { dest.write(buf,0,count); }
    }
    private Chunk chunk;

    // Only store a chunk after its response status and transaction ID are verified.
    void cache(Photo p, File file) throws IOException { cache(p,file,null); }
    void cache(Photo p, File file, Progress listener) throws IOException {
        length = p.size;
        try { download(p, file, listener); }
        finally { progress = null; }
    }
    private boolean matchesCache(RandomAccessFile file,int id,int offset,int count) throws IOException {
        byte[] local = new byte[count];
        file.seek(offset);
        file.readFully(local);
        return Arrays.equals(local, get(0x101b,id,offset,count).array());
    }
    private static final class PhotoChanged extends IOException {
        PhotoChanged() { super("相机文件已变化，请刷新图库"); }
    }
    private void download(Photo p, File file, Progress listener) throws IOException {
        if (!p.key().equals(new Photo(p.id, get(0x1008, p.id)).key()))
            throw new PhotoChanged();
        if (partial && p.size > CHUNK) {
            try (RandomAccessFile dest = new RandomAccessFile(file, "rw")) {
                if (dest.length() > p.size) dest.setLength(0);
                int offset = (int)dest.length();
                if (offset > 0) {
                    int head = Math.min(65536,offset);
                    int tail = Math.min(65536,offset-head);
                    if (!matchesCache(dest,p.id,0,head) ||
                            (tail>0 && !matchesCache(dest,p.id,offset-tail,tail))) {
                        dest.setLength(0);
                        offset = 0;
                    }
                }
                dest.seek(offset);
                if(offset>0 && offset<p.size) partialResumes++;
                progress = listener;
                if (progress != null) progress.received(offset, length);
                while (offset < p.size) {
                    int n = Math.min(CHUNK, p.size-offset);
                    base = offset;
                    if(chunk==null) chunk=new Chunk();
                    receive(0x101b,new int[]{p.id,offset,n},chunk,n);
                    if(chunk.size()==0 || chunk.size()>n) throw new IOException("无效的原图分块");
                    chunk.commit(dest);
                    committedChunks++;
                    offset+=chunk.size();
                }
                return;
            } catch (Refused e) {
                if (e.code!=0x2005 && e.code!=0x2006 && e.code!=0x201d) throw e;
                partial = false;
                chunk = null;
            }
        }
        base = 0;
        progress = listener;
        if (progress != null) progress.received(0, length);
        File waiting = new File(file.getPath()+".receiving");
        try {
            for (int attempt=0;;attempt++) {
                try (FileOutputStream out = new FileOutputStream(waiting)) {
                    if (request(0x1009, new int[]{p.id}, out, p.size) != p.size)
                        throw new IOException("文件大小不匹配");
                    break;
                } catch (Refused e) {
                    if (e.code!=0x2019 || attempt>=2) throw e;
                    busyRetries++;
                    try { Thread.sleep(350); }
                    catch (InterruptedException stop) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                }
            }
            java.nio.file.Files.move(waiting.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            java.nio.file.Files.deleteIfExists(waiting.toPath());
        }
    }

    private List<Integer> scan() throws IOException {
        Set<Integer> list = new LinkedHashSet<>();
        int[] stores = array(get(0x1004));
        if (stores.length > 16) throw new IOException("存储区数量异常");
        for (int store : stores) {
            if ((store & 65535) == 0) continue;
            int[] ids = array(get(0x1007, store, 0, 0));
            if (ids.length + list.size() > 500000) throw new IOException("照片列表过大");
            for (int id : ids) list.add(id);
        }
        return new ArrayList<>(list);
    }

    Set<Integer> baseline() throws IOException {
        return new LinkedHashSet<>(scan());
    }

    // Owned by the camera worker. The directory snapshot detects arrivals, while
    // pending tracks work until the album writer confirms a save or a duplicate.
    static final class Watch {
        static final int PER_ROUND=8, MAX_PENDING=100, MAX_TRIES=5;
        interface Receiver { boolean save(Photo photo) throws IOException; }
        static final class Overflow extends IOException {
            Overflow() { super("待处理文件超过 100 个，自动传图已停止，请刷新图库手动选择"); }
        }
        static final class BusyLimit extends IOException {
            BusyLimit() { super("相机持续忙碌，自动传图已暂停，请等待写卡结束"); }
        }
        private final Camera camera;
        private Set<Integer> seen;
        private final LinkedHashMap<Integer,Integer> pending=new LinkedHashMap<>();
        private int saved, duplicates, missed, busyRounds;
        Watch(Camera camera, Set<Integer> initial) {
            this.camera=camera;
            seen=initial;
        }
        int pendingCount() { return pending.size(); }
        int savedCount() { return saved; }
        int duplicateCount() { return duplicates; }
        int missedCount() { return missed; }
        boolean ready() { return seen!=null; }
        boolean waitingForCard() { return busyRounds>0; }
        String summary() {
            return "已存 "+saved+" 张 · 已有 "+duplicates+" 张 · 待处理 "+pending.size()+
                (missed==0 ? "" : " · 未传 "+missed);
        }
        private void defer(int id) {
            int count=pending.remove(id)+1;
            if(count<MAX_TRIES) pending.put(id,count);
            else missed++;
        }
        void poll(Reconnect retry, java.util.function.BooleanSupplier active, Receiver receiver) throws IOException {
            if(!active.getAsBoolean()) return;
            Set<Integer> now;
            try {
                now=camera.recover(retry,camera::baseline);
                busyRounds=0;
            } catch(Refused e) {
                if(camera.closed || e.code!=0x2019) throw e;
                if(++busyRounds>=MAX_TRIES) {
                    busyRounds=0;
                    throw new BusyLimit();
                }
                return;
            }
            if(seen==null) { seen=now; return; }
            int remaining=pending.size();
            pending.keySet().retainAll(now);
            missed+=remaining-pending.size();
            for(int id:now) {
                if(seen.contains(id)) continue;
                if(pending.size()>=MAX_PENDING) throw new Overflow();
                pending.put(id,0);
            }
            seen=now;
            int processed=0;
            for(int id:new ArrayList<>(pending.keySet())) {
                if(processed++>=PER_ROUND || !active.getAsBoolean()) return;
                try {
                    Photo photo=camera.recover(retry,()->new Photo(id,camera.get(0x1008,id)));
                    if(!photo.supported() || photo.raw()) {
                        pending.remove(id);
                        continue;
                    }
                    if(photo.size==0) { defer(id); continue; }
                    if(!photo.valid()) {
                        missed++;
                        pending.remove(id);
                        continue;
                    }
                    if(!active.getAsBoolean()) return;
                    if(receiver.save(photo)) saved++;
                    else duplicates++;
                    pending.remove(id);
                } catch(Refused e) {
                    if(camera.closed || (e.code!=0x2009 && e.code!=0x2019)) throw e;
                    defer(id);
                } catch(PhotoChanged e) {
                    defer(id);
                }
            }
        }
    }

    void reload() throws IOException {
        // Replace the old snapshot only after a complete directory read.
        List<Integer> ids=scan();
        cursor=handlesLength(ids);
        thumbnails.clear();
        thumbBytes=0;
    }

    // Session-scoped LRU. Callers only decode the returned bytes.
    byte[] thumb(Photo p) throws IOException {
        byte[] data = thumbnails.get(p);
        if (data != null) { thumbHits++; return data; }
        thumbRequests++;
        try { data = get(0x100a, p.id).array(); }
        catch(Refused e) { thumbFailures++; throw e; }
        if(data.length==0) thumbFailures++;
        if (data.length > 0 && data.length <= (1 << 20)) {
            thumbnails.put(p, data);
            thumbBytes += data.length;
            Iterator<byte[]> oldest = thumbnails.values().iterator();
            while (thumbBytes > (8 << 20) || thumbnails.size() > 128) {
                thumbBytes -= oldest.next().length;
                oldest.remove();
            }
        }
        return data;
    }
    interface Decoder { boolean accepts(File file) throws IOException; }

    // A probe must exercise the wire, never a warm thumbnail or an existing partial file.
    String checkJPEG(Photo photo, File folder, Reconnect network, Progress listener,
                     Decoder decoder) throws IOException {
        if (!photo.valid() || photo.raw()) throw new IOException("请只选择一张 JPEG");
        final int previous = reconnects;
        long start = System.nanoTime();
        Set<Integer> current = recover(network, this::baseline);
        if (!current.contains(photo.id)) throw new IOException("照片已移除，请重新连接");
        Photo live = recover(network, ()->lookup(photo.id));
        if (live==null || !live.key().equals(photo.key())) throw new IOException("照片信息已变化，请重新连接");
        long listed = System.nanoTime();
        String thumb;
        try {
            byte[] data = recover(network, ()->get(0x100a, photo.id).array());
            thumb = data.length>0 ? "收到" : "空";
        } catch (Refused e) {
            thumb = String.format(Locale.ROOT,"不可用 0x%04X",e.code);
        }
        long fetched = System.nanoTime();
        stage = "自检临时文件";
        File temp = File.createTempFile("zlink-check-", ".jpg", folder);
        try {
            long begin = System.nanoTime();
            recover(network, ()->{ cache(photo,temp,listener); return null; });
            long elapsed = Math.max(1,System.nanoTime()-begin);
            stage = "自检文件校验";
            if (temp.length()!=photo.size) throw new IOException("自检文件长度不符");
            try (DataInputStream input = new DataInputStream(new FileInputStream(temp))) {
                if (input.readUnsignedShort()!=0xffd8) throw new IOException("JPEG 文件头异常");
            }
            stage = "自检解码";
            if (!decoder.accepts(temp)) throw new IOException("系统无法解码 JPEG");
            return String.format(Locale.ROOT,
                "JPEG 自检通过 · 目录 %d ms · 缩略图%s %d ms\n原图 %.2f MB · %d ms · %.2f MB/s · 重连 %d · 试解码通过",
                (listed-start)/1000000,thumb,(fetched-listed)/1000000,photo.size/1e6,
                elapsed/1000000,photo.size*1000.0/elapsed,reconnects-previous);
        } finally {
            java.nio.file.Files.deleteIfExists(temp.toPath());
        }
    }

    void save(Photo p, OutputStream to) throws IOException {
        if (!p.key().equals(new Photo(p.id, get(0x1008,p.id)).key()))
            throw new IOException("相机文件已变化，请重连");
        if (request(0x1009, new int[]{p.id}, to, p.size) != p.size)
            throw new IOException("文件大小不匹配");
    }
    void finish() {
        try {
            if (cmd != null && !closed) {
                cmd.setSoTimeout(1000);
                get(0x1003);
            }
        } catch (IOException ignored) { }
        finally { close(); }
    }
    public void close() {
        retired = true;
        drop();
    }
    private void drop() {
        closed = true;
        for (Socket s : new Socket[]{cmd, events})
            if (s != null) try { s.close(); } catch (IOException ignored) { }
    }
}
