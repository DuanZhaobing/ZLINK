package dev.zlink;
import java.util.*;
import java.io.ByteArrayOutputStream;
import java.util.zip.CRC32;
import javax.net.SocketFactory;

public class Check {
    private static void checkGuard(Camera c,String mode) throws Exception {
        LinkGuard guard=new LinkGuard();
        guard.foreground=true;
        if(guard.keepScreen(true,false) || guard.delay(0,true,true)!=-1) throw new AssertionError("default on");
        if(!guard.keepScreen(false,true)) throw new AssertionError("lost transfer flag");
        if(mode.equals("idle-wake")) {
            guard.leave(true);
            if(guard.keepScreen(true,true) || guard.delay(90000,true,true)!=-1)
                throw new AssertionError("background check");
            guard.foreground=true;
            if(guard.delay(120000,true,true)!=750 || guard.delay(120750,true,true)!=0 || !guard.beginCheck())
                throw new AssertionError("missing wake check");
            c.checkLink();
            if(guard.delay(130000,true,true)!=-1) throw new AssertionError("unexpected repeat");
            return;
        }
        guard.enabled=true;
        if(!guard.keepScreen(true,false) || guard.keepScreen(false,false)) throw new AssertionError("screen");
        if(mode.equals("idle-schedule")) {
            for(long now=0;now<=180000;now+=500) {
                if(guard.delay(now,true,true)!=0) continue;
                if(guard.beginCheck()) throw new AssertionError("unexpected return");
                if(!c.checkLink()) throw new AssertionError("busy");
                if(guard.delay(now,true,true)!=20000) throw new AssertionError("duplicate timer");
            }
            return;
        }
        if(guard.delay(0,true,true)!=20000 || guard.delay(19999,true,false)!=-1 ||
           guard.delay(20000,true,true)!=20000 || guard.delay(40000,false,true)!=-1)
            throw new AssertionError("idle while working or disconnected");
        guard.leave(true);
        if(guard.keepScreen(true,false) || guard.delay(60000,true,true)!=-1)
            throw new AssertionError("stayed awake");
        guard.delay(60001,false,true);
        guard.foreground=true;
        if(guard.delay(60010,true,true)!=20000) throw new AssertionError("stale return");
        guard.enabled=false;
        if(guard.keepScreen(true,false) || guard.delay(90000,true,true)!=-1) throw new AssertionError("disabled");
    }

    private static void checkIdle(Camera c, String mode) throws Exception {
        Camera.Photo first=c.next();
        int cursor=c.cursor;
        int[] original=c.handles;
        if(mode.equals("idle-stop")) {
            c.close();
            try { c.checkLink(); throw new AssertionError("retired camera probed"); }
            catch(java.io.InterruptedIOException expected) { return; }
        }
        if(mode.equals("idle-ok") || mode.equals("idle-busy")) {
            if(c.checkLink()!=mode.equals("idle-ok")) throw new AssertionError("wrong response");
            if(!c.checkLink()) throw new AssertionError("second check failed");
        } else {
            long start=System.nanoTime();
            try { c.checkLink(); throw new AssertionError("missed drop"); }
            catch(java.io.IOException e) {
                if(mode.equals("idle-wrong-tid")) {
                    if(c.canRestoreLink() || !e.getMessage().contains("错序")) throw e;
                    return;
                }
                if(mode.equals("idle-timeout") && (!(e instanceof java.net.SocketTimeoutException)
                    || System.nanoTime()-start>8000000000L)) throw e;
                if(mode.equals("idle-anonymous")) {
                    if(c.canRestoreLink()) throw new AssertionError("anonymous restore");
                    return;
                }
                if(!c.canRestoreLink()) throw e;
            }
            if(mode.equals("idle-missing")) {
                try {
                    c.recover(n->{throw new java.net.ConnectException();},c::checkLink);
                    throw new AssertionError("missing route");
                } catch(java.net.ConnectException expected) {
                    if(!c.canRestoreLink()) throw new AssertionError("cannot retry later");
                }
            }
            try {
                if(!c.recover(n->SocketFactory.getDefault(),c::checkLink) || c.canRestoreLink())
                    throw new AssertionError("not restored");
                if(mode.equals("idle-swap")) throw new AssertionError("accepted replacement");
            } catch(java.io.IOException e) {
                if(!mode.equals("idle-swap") || !e.getMessage().contains("身份变化") || c.canRestoreLink()) throw e;
                return;
            }
        }
        if(c.handles!=original || c.cursor!=cursor || c.next().id==first.id) throw new AssertionError("cursor changed");
        System.out.println(c.metrics());
    }

    private static void checkWatch(Camera c, String mode, java.io.File file) throws Exception {
        Camera.Reconnect routes=n->SocketFactory.getDefault();
        if(mode.equals("watch-reload")) {
            Camera.Photo first=c.next();
            c.thumb(first);
            c.recover(routes,()->{ c.reload(); return null; });
            if(c.cursor!=5 || c.next().id!=5) throw new AssertionError("stale directory");
            c.thumb(c.next());
            return;
        }
        Camera.Watch watch=new Camera.Watch(c,null);
        Camera.Watch.Receiver noHistory=p->{throw new AssertionError("historical file");};
        watch.poll(routes,()->true,noHistory);
        if(mode.equals("watch-start-busy")) {
            if(watch.ready() || !watch.waitingForCard()) throw new AssertionError("premature readiness");
            watch.poll(routes,()->true,noHistory);
        }
        if(!watch.ready() || watch.waitingForCard()) throw new AssertionError("baseline missing");
        if(mode.equals("watch-card-busy")) {
            for(int i=1;i<=5;i++) {
                try {
                    watch.poll(routes,()->true,noHistory);
                    if(!watch.waitingForCard() || i==5) throw new AssertionError("busy limit");
                } catch(Camera.Watch.BusyLimit expected) {
                    if(i!=5 || !watch.ready()) throw expected;
                }
            }
        }
        Set<Integer> committed=new LinkedHashSet<>();
        boolean[] enabled={true};
        Camera.Watch.Receiver sink=photo->{
            if(photo.raw() || photo.id<4) throw new AssertionError("unexpected file");
            if(mode.equals("watch-pause") && photo.id==5) return false;
            c.recover(routes,()->{ c.cache(photo,file); return null; });
            if(file.length()!=photo.size || !committed.add(photo.id)) throw new AssertionError("duplicate or short");
            if(mode.equals("watch-pause") && photo.id==4) enabled[0]=false;
            return true;
        };
        if(mode.equals("watch-limit")) {
            try { watch.poll(routes,()->true,sink); throw new AssertionError("overflow ignored"); }
            catch(Camera.Watch.Overflow expected) { return; }
        }
        if(mode.equals("watch-store")) {
            try {
                watch.poll(routes,()->true,photo->{throw new java.io.IOException("album");});
                throw new AssertionError("ignored storage failure");
            } catch(java.io.IOException e) {
                if(!"album".equals(e.getMessage()) || watch.pendingCount()!=2 || watch.savedCount()!=0) throw e;
            }
        }
        for(int round=0;round<7;round++) {
            int before=committed.size();
            watch.poll(routes,()->enabled[0],sink);
            if(committed.size()-before>Camera.Watch.PER_ROUND) throw new AssertionError("round too big");
            if(round==0 && mode.equals("watch-pause")) {
                if(watch.pendingCount()!=2 || watch.savedCount()!=1) throw new AssertionError("pause lost items");
                watch.poll(routes,()->false,sink);
                if(watch.pendingCount()!=2) throw new AssertionError("paused watcher ran");
                enabled[0]=true;
            }
            if(round==0 && mode.equals("watch-burst") && watch.savedCount()!=8) throw new AssertionError();
        }
        int missed=mode.equals("watch-stuck") || mode.equals("watch-removed") ? 1:0;
        int duplicates=mode.equals("watch-pause")?1:0;
        int count=mode.equals("watch-burst")?25:mode.equals("watch-pause")?3:2-missed;
        if(watch.pendingCount()!=0 || watch.savedCount()!=count || watch.missedCount()!=missed ||
                watch.duplicateCount()!=duplicates || committed.size()!=count)
            throw new AssertionError(watch.summary());
        if(watch.summary().contains("DSC") || watch.summary().contains("SIM")) throw new AssertionError();
    }

    private static void checkGallery(Camera c,String mode) throws Exception {
        Camera.Photo a=c.next(), b=c.next(), d=c.next();
        List<Camera.Photo> page=Arrays.asList(a,b,d);
        Gallery<byte[]> gallery=new Gallery<>(1024,2,bytes->bytes.length);
        gallery.show(page);
        if(mode.equals("gallery-order")) {
            Gallery.Request<byte[]> request=gallery.next(Camera.Format.JPEG,p->p==d || p==b);
            if(request.photo!=d) throw new AssertionError("invisible or filtered image first");
            gallery.complete(request,c.thumb(request.photo));
            request=gallery.next(Camera.Format.JPEG,p->true);
            if(request.photo!=a) throw new AssertionError("skipped visible photo");
            gallery.complete(request,c.thumb(request.photo));
            if(gallery.next(Camera.Format.JPEG,p->true)!=null) throw new AssertionError("extra request");
            gallery.show(page);
            for(int i=0;i<2;i++) {
                request=gallery.next(Camera.Format.JPEG,p->true);
                if(request.cached==null) throw new AssertionError("page cache missed");
                gallery.complete(request,request.cached);
            }
            if(gallery.next(Camera.Format.NEF,p->true).photo!=b) throw new AssertionError("RAW filter");
            System.out.println(gallery.metrics());
        } else if(mode.equals("gallery-stale")) {
            Gallery.Request<byte[]> old=gallery.next(Camera.Format.ALL,p->true);
            gallery.show(Collections.singletonList(b));
            if(gallery.complete(old,c.thumb(a)) || gallery.image(a)!=null) throw new AssertionError("stale tile");
            Gallery.Request<byte[]> current=gallery.next(Camera.Format.ALL,p->true);
            if(current.photo!=b || !gallery.complete(current,null) ||
                    gallery.complete(current,new byte[1]) || gallery.next(Camera.Format.ALL,p->true)!=null)
                throw new AssertionError("unavailable thumbnail loop");
            gallery.reset();
            gallery.show(page);
            if(gallery.next(Camera.Format.ALL,p->true).cached!=null) throw new AssertionError("session leaked");
        } else if(mode.equals("gallery-lru")) {
            for(Camera.Photo p:Arrays.asList(a,b,a,d)) {
                gallery.show(Collections.singletonList(p));
                Gallery.Request<byte[]> request=gallery.next(Camera.Format.ALL,q->true);
                gallery.complete(request,new byte[320]);
            }
            gallery.show(page);
            if(gallery.next(Camera.Format.ALL,p->p==b).cached!=null ||
                    gallery.next(Camera.Format.ALL,p->p==a).cached==null) throw new AssertionError("wrong eviction");
            gallery.complete(gallery.next(Camera.Format.ALL,p->p==b),new byte[800]);
            gallery.show(page);
            if(gallery.next(Camera.Format.ALL,p->p==a).cached!=null ||
                    gallery.next(Camera.Format.ALL,p->p==d).cached!=null) throw new AssertionError("byte cap");
            Gallery.Request<byte[]> large=gallery.next(Camera.Format.ALL,p->p==d);
            gallery.complete(large,new byte[2048]);
            if(gallery.image(d)==null) throw new AssertionError("large thumbnail not displayed");
            gallery.show(page);
            if(gallery.next(Camera.Format.ALL,p->p==d).cached!=null) throw new AssertionError("oversize retained");
            gallery.trim();
            if(gallery.next(Camera.Format.ALL,p->p==b).cached!=null) throw new AssertionError("trim failed");
        } else if(mode.equals("gallery-review")) {
            Gallery.Selection active=new Gallery.Selection();
            active.addAll(Arrays.asList(a,b,d,a));
            Gallery.Review cancelled=new Gallery.Review(active);
            cancelled.keep[0]=false;
            if(active.size()!=3 || active.bytes()!=a.size+b.size+d.size) throw new AssertionError("pending selection");
            Gallery.Review review=new Gallery.Review(active);
            review.keep[1]=false;
            review.apply(active);
            if(!new ArrayList<>(active).equals(Arrays.asList(a,d)) || active.bytes()!=a.size+d.size)
                throw new AssertionError("wrong order or size");
            active.removeAll(page);
            if(!active.isEmpty() || active.bytes()!=0) throw new AssertionError("page deselection");
            active.addAll(page);
            active.removeAll(Collections.singletonList(a));
            if(active.bytes()!=b.size+d.size) throw new AssertionError("removal");
            active.clear();
            if(active.bytes()!=0) throw new AssertionError("reset");
        } else if(mode.equals("gallery-privacy")) {
            try { c.thumb(a); throw new AssertionError("expected refusal"); }
            catch(Camera.Refused failure) { System.out.println(c.report(failure)); }
            for(Exception e:Arrays.asList(new java.net.NoRouteToHostException("10.0.0.7"),
                    new java.io.IOException("PRIVATE DSC_9876.JPG"),new Camera.Refused(0x1009,0x2019),
                    new Camera.Refused(0x1002,0x201e),new Camera.HandshakeFailure(2))) {
                System.out.println(Camera.advice(e));
            }
            System.out.println(c.metrics());
        } else if(mode.equals("gallery-same-name")) {
            if(!b.key().equals(d.key()) || b.id==d.id) throw new AssertionError("fixture");
            c.thumb(b);
            c.thumb(d);
            c.thumb(b);
        } else throw new AssertionError(mode);
    }

    public static void main(String[] args) throws Exception {
        if(args.length==3 && args[2].startsWith("route-")) {
            String mode=args[2];
            int[] probes={0};
            try(Camera c=new Camera()) {
                try {
                    c.connect(attempt->{
                        probes[0]++;
                        if(mode.equals("route-ambiguous")) throw new java.io.IOException("multiple networks");
                        if(mode.equals("route-cancel") && probes[0]==3) c.close();
                        if(mode.equals("route-late") && probes[0]==5 && attempt==2) return SocketFactory.getDefault();
                        throw new java.net.NoRouteToHostException();
                    },"127.0.0.1",Integer.parseInt(args[0]),UUID.randomUUID());
                    if(!mode.equals("route-late") || c.cursor!=4) throw new AssertionError();
                } catch(java.io.IOException e) {
                    if(mode.equals("route-ambiguous") && probes[0]==1) return;
                    if(mode.equals("route-cancel") && probes[0]==3 && e instanceof java.io.InterruptedIOException) return;
                    if(mode.equals("route-missing") && probes[0]==9 && e instanceof java.net.NoRouteToHostException) return;
                    throw e;
                }
            }
            return;
        }
        if(args.length==3 && args[2].startsWith("session-")) {
            try(Camera c=new Camera()) {
                try {
                    c.connect(n->SocketFactory.getDefault(),"127.0.0.1",Integer.parseInt(args[0]),UUID.randomUUID());
                    if(!args[2].equals("session-ok") || c.cursor!=4) throw new AssertionError();
                } catch(java.io.IOException e) {
                    String expected=args[2].substring(8);
                    if(expected.equals("ok") || !c.report(e).contains(expected)) throw e;
                }
            }
            return;
        }
        if(args.length==3 && args[2].startsWith("hotspot-")) {
            for(String ip:new String[]{"10.10.1.1","172.16.1.1","192.168.1.1","169.254.1.2"})
                if(!ip.equals(Camera.hotspotAddress(java.util.Arrays.asList(ip,ip)))) throw new AssertionError();
            for(String ip:new String[]{"127.0.0.1","8.8.8.8","172.32.0.1","192.168.0.256","10.1.01.1","10.0.1."})
                if(Camera.hotspotAddress(java.util.Collections.singleton(ip))!=null) throw new AssertionError();
            if(Camera.hotspotAddress(java.util.Arrays.asList("10.0.0.1","192.168.1.1"))!=null) throw new AssertionError();
            try(Camera c=new Camera(true)) {
                try {
                    c.connect(attempt->{
                        if(!"127.0.0.1".equals(c.targetAddress())) throw new AssertionError("wrong route");
                        if(attempt==0) throw new java.net.NoRouteToHostException();
                        return SocketFactory.getDefault();
                    }, "127.0.0.1",Integer.parseInt(args[0]),UUID.randomUUID());
                    if(!args[2].equals("hotspot-ok") || c.cursor!=4) throw new AssertionError();
                } catch(java.io.IOException error) {
                    if(!args[2].equals("hotspot-reject") || !error.getMessage().contains("尼康")) throw error;
                }
            }
            return;
        }
        try (Camera c = new Camera()) {
            c.connect(attempt->SocketFactory.getDefault(), "127.0.0.1", Integer.parseInt(args[0]), UUID.randomUUID());
            if(args.length==3 && Arrays.asList("idle-schedule","idle-wake","idle-cancel").contains(args[2])) {
                checkGuard(c,args[2]);
                return;
            }
            if(args.length==3 && args[2].startsWith("idle-")) {
                checkIdle(c,args[2]);
                return;
            }
            if(args.length==3 && args[2].startsWith("gallery-")) {
                checkGallery(c,args[2]);
                return;
            }
            if(args.length==3 && args[2].startsWith("watch-")) {
                checkWatch(c,args[2],new java.io.File(args[1]));
                return;
            }
            if(args.length==3 && args[2].startsWith("chunk-")) {
                Camera.Photo jpeg=c.next(), raw=c.next();
                java.io.File file=new java.io.File(args[1]);
                c.thumb(jpeg);
                c.thumb(jpeg);
                int repeat=args[2].equals("chunk-repeat")?24:1;
                long previous=-1;
                for(int i=0;i<repeat;i++) {
                    try(java.io.RandomAccessFile out=new java.io.RandomAccessFile(file,"rw")) { out.setLength(0); }
                    try {
                        c.cache(raw,file);
                        if(args[2].equals("chunk-sequence")) throw new AssertionError("bad response accepted");
                    } catch(java.io.IOException e) {
                        if(!args[2].equals("chunk-sequence") || !e.getMessage().contains("错序")) throw e;
                        break;
                    }
                    CRC32 crc=new CRC32();
                    try(java.io.FileInputStream in=new java.io.FileInputStream(file)) {
                        byte[] buf=new byte[65536];
                        int read;
                        while((read=in.read(buf))!=-1) crc.update(buf,0,read);
                    }
                    if(file.length()!=raw.size || (previous!=-1 && previous!=crc.getValue()))
                        throw new AssertionError("invalid batch copy");
                    previous=crc.getValue();
                }
                System.out.println(c.metrics());
                return;
            }
            if(args.length==3 && args[2].equals("meter")) {
                Camera.Photo jpeg=c.next(), raw=c.next();
                Camera.BatchMeter meter=new Camera.BatchMeter(java.util.Arrays.asList(jpeg,raw,raw));
                if(meter.total!=jpeg.size+2L*raw.size || meter.permille(0)!=0) throw new AssertionError();
                meter.finish(jpeg); // already present in the album
                int before=meter.permille(raw.size/2);
                if(before<249 || before>251 || meter.permille(0)>1 ||
                        meter.permille(raw.size/2)!=before) throw new AssertionError("retry counted twice");
                meter.finish(raw);
                if(meter.permille(0)!=500 || meter.permille(raw.size)!=999)
                    throw new AssertionError("premature completion");
                meter.finish(raw);
                if(meter.permille(0)!=1000) throw new AssertionError("batch did not finish");
                meter=new Camera.BatchMeter(java.util.Collections.nCopies(500000,raw));
                if(meter.total!=500000L*raw.size || meter.total<Integer.MAX_VALUE)
                    throw new AssertionError("overflow");
                return;
            }
            if(args.length==3 && args[2].startsWith("preview-")) {
                String mode=args[2];
                java.io.File copy=new java.io.File(args[1]);
                Camera.Photo jpeg=c.next(), raw=c.next();
                Camera.Photo photo=mode.equals("preview-raw")?raw:jpeg;
                try(Camera.Preview preview=c.preview(photo,copy.getParentFile(),n->SocketFactory.getDefault(),null)) {
                    if(mode.equals("preview-failed")) throw new AssertionError("failed transaction accepted");
                    if(mode.equals("preview-cancel")) return;
                    if(mode.equals("preview-short")) {
                        try(java.io.RandomAccessFile f=new java.io.RandomAccessFile(preview.original(),"rw")) {
                            f.setLength(photo.size-1);
                        }
                        try {
                            preview.original();
                            throw new AssertionError("short preview accepted");
                        } catch(java.io.IOException expected) { return; }
                    }
                    if(preview.photo!=photo) throw new AssertionError("different preview");
                    java.nio.file.Files.copy(preview.original().toPath(),copy.toPath());
                } catch(java.io.IOException e) {
                    if(!mode.equals("preview-failed")) throw e;
                }
                return;
            }
            if(args.length==3 && args[2].equals("filter")) {
                java.util.List<Camera.Photo> page=java.util.Arrays.asList(c.next(),c.next(),c.next());
                java.util.List<Camera.Photo> jpeg=Camera.Format.JPEG.filter(page);
                java.util.List<Camera.Photo> raw=Camera.Format.NEF.filter(page);
                if(Camera.Format.ALL.filter(page).size()!=3 || jpeg.size()!=2 || raw.size()!=1 ||
                    jpeg.get(0).id!=4 || jpeg.get(1).id!=2 || raw.get(0).id!=3) throw new AssertionError();
                java.util.Set<Camera.Photo> selected=new java.util.LinkedHashSet<>(page);
                selected.removeAll(jpeg);
                if(selected.size()!=1 || !selected.containsAll(raw)) throw new AssertionError();
                return;
            }
            if(args.length==3 && args[2].startsWith("queue-")) {
                java.nio.file.Path path=java.nio.file.Paths.get(args[1]);
                if(args[2].equals("queue-start")) {
                    java.util.List<Camera.Photo> batch=java.util.Arrays.asList(c.next(),c.next(),c.next());
                    Camera.Batch journal=Camera.Batch.start(c,batch);
                    java.nio.file.Files.write(path,journal.encode().getBytes("UTF-8"));
                    return;
                }
                String text=new String(java.nio.file.Files.readAllBytes(path),"UTF-8");
                try {
                    Camera.Batch journal=Camera.Batch.read(text,1);
                    java.util.List<Camera.Photo> rest=journal.restore(c,n->SocketFactory.getDefault(),
                        (checked,total)->!args[2].equals("queue-pause") || checked==0);
                    if(!args[2].equals("queue-ok") || rest.size()!=2 || rest.get(0).id!=3 || rest.get(1).id!=2)
                        throw new AssertionError("wrong queue");
                    c.next();
                    if(!rest.get(0).equals(c.next())) throw new AssertionError("selection differs");
                    for(Camera.Photo photo:rest) c.save(photo,new ByteArrayOutputStream());
                    if(Camera.Batch.read(text,3).size()!=0) throw new AssertionError("completed batch retained");
                } catch(java.util.concurrent.CancellationException e) {
                    if(!args[2].equals("queue-pause")) throw e;
                } catch(Camera.Batch.Mismatch e) {
                    if(!args[2].equals("queue-reject")) throw e;
                }
                return;
            }
            if(args.length==3 && args[2].startsWith("probe")) {
                Camera.Photo photo=c.next();
                if(args[2].equals("probe-raw")) photo=c.next();
                if(args[2].equals("probe-warm")) c.thumb(photo);
                try {
                    System.out.println(c.checkJPEG(photo,new java.io.File(args[1]),
                        n->SocketFactory.getDefault(),null,file->!args[2].equals("probe-decode")));
                } catch(java.io.IOException failure) {
                    System.out.println("JPEG 自检失败 · "+c.report(failure));
                }
                return;
            }
            if(args.length==3 && args[2].equals("truncated")) {
                try {
                    c.next();
                    throw new AssertionError("short metadata accepted");
                } catch(java.io.IOException expected) {
                    if(!c.report(expected).contains("0x1008")) throw new AssertionError();
                }
                return;
            }
            if(args.length==3 && args[2].equals("batch-recover")) {
                if(c.cursor!=256) throw new AssertionError("unexpected batch size");
                java.io.File file=new java.io.File(args[1]);
                byte[] expected=null;
                for(int id=260;id>=5;id--) {
                    Camera.Photo p=c.next();
                    if(p.id!=id) throw new AssertionError("wrong cursor after reconnect");
                    c.recover(n->SocketFactory.getDefault(),()->{ c.cache(p,file); return null; });
                    byte[] saved=java.nio.file.Files.readAllBytes(file.toPath());
                    if(saved.length!=p.size || (expected!=null && !java.util.Arrays.equals(expected,saved)))
                        throw new AssertionError("incomplete JPEG");
                    expected=saved;
                }
                return;
            }
            if(args.length==3 && args[2].equals("batch")) {
                if(c.cursor!=128) throw new AssertionError("duplicate handles");
                while(c.cursor>0) {
                    Camera.Photo p=c.next();
                    java.io.File file=new java.io.File(args[1]);
                    c.cache(p,file);
                    if(file.length()!=p.size) throw new AssertionError();
                }
                return;
            }
            if(args.length==3 && args[2].equals("pending")) {
                java.util.Set<Integer> prior = c.baseline();
                prior.remove(4);
                Camera.Watch watch=new Camera.Watch(c,prior);
                watch.poll(n->SocketFactory.getDefault(),()->true,p->true);
                if(watch.savedCount()!=0 || watch.pendingCount()!=1) throw new AssertionError();
                for(int i=0;i<2;i++) watch.poll(n->SocketFactory.getDefault(),()->true,p->true);
                if(watch.savedCount()!=1 || watch.pendingCount()!=0) throw new AssertionError();
                return;
            }
            if (!c.model.contains("Z50II") || c.cursor != 4) throw new AssertionError();
            if(args.length==3 && args[2].equals("progress")) {
                Camera.Photo first = c.next();
                if(c.thumb(first) != c.thumb(first)) throw new AssertionError("cache miss");
                Camera.Photo raw = c.next();
                java.util.List<Integer> samples = new java.util.ArrayList<>();
                c.cache(raw, new java.io.File(args[1]), (n,total)->{
                    if(total!=raw.size || n>total || (!samples.isEmpty() && n<=samples.get(samples.size()-1)))
                        throw new AssertionError("invalid position");
                    samples.add(n);
                });
                if(samples.size()<3 || samples.get(0)!=2097152 || samples.get(samples.size()-1)!=raw.size)
                    throw new AssertionError("bad resume progress");
                return;
            }
            if(args.length==3 && args[2].startsWith("recover")) {
                c.next();
                Camera.Photo raw = c.next();
                int original=c.cursor;
                java.io.File file=new java.io.File(args[1]);
                try {
                    c.recover(attempt->SocketFactory.getDefault(),()->{c.cache(raw,file);return null;});
                    if(!args[2].equals("recover") || c.cursor!=original) throw new AssertionError("unexpected recovery");
                } catch(java.io.IOException e) {
                    if(args[2].equals("recover")) throw e;
                    if(args[2].equals("recover-swap") && !e.getMessage().contains("身份变化")) throw e;
                }
                String report=c.report(null);
                if(report.contains("SIM") || report.contains("127.0.0.1") || report.contains("DSC_")) throw new AssertionError(report);
                c.finish();
                return;
            }
            if(args.length==3 && args[2].startsWith("cache")) {
                java.util.Set<Integer> prior = c.baseline();
                Camera.Watch initial=new Camera.Watch(c,prior);
                initial.poll(n->SocketFactory.getDefault(),()->true,p->{ throw new AssertionError("historical photo"); });
                prior.remove(4);
                prior.remove(3);
                Camera.Watch watch=new Camera.Watch(c,prior);
                watch.poll(n->SocketFactory.getDefault(),()->true,p->p.id==4);
                if(watch.savedCount()!=1 || watch.duplicateCount()!=0) throw new AssertionError("JPEG selection failed");
                c.next();
                Camera.Photo raw = c.next();
                try {
                    c.cache(raw,new java.io.File(args[1]));
                    if(args[2].equals("cache-drop")) throw new AssertionError("undetected drop");
                } catch(java.io.IOException e) {
                    if(!args[2].equals("cache-drop")) throw e;
                }
                c.finish();
                return;
            }
            Camera.Photo jpeg = c.next();
            if (jpeg.raw() || c.thumb(jpeg)[0] != -1) throw new AssertionError();
            Camera.Photo raw = c.next();
            if (!raw.raw()) throw new AssertionError();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try {
                c.save(raw, bytes);
                if (args.length == 3) throw new AssertionError("fault not detected");
            } catch (java.io.IOException e) {
                if (args.length == 3) return;
                throw e;
            }
            CRC32 crc = new CRC32();
            crc.update(bytes.toByteArray());
            if (bytes.size() != 588804 || !args[1].equals(Long.toString(crc.getValue()))) throw new AssertionError();
            c.finish();
        }
    }
}
