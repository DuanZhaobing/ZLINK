package dev.zlink;
import java.util.UUID;
import java.io.ByteArrayOutputStream;
import java.util.zip.CRC32;
import javax.net.SocketFactory;

public class Check {
    public static void main(String[] args) throws Exception {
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
                if(!c.changes(prior).isEmpty() || prior.contains(4)) throw new AssertionError();
                if(c.changes(prior).size()!=1 || !c.changes(prior).isEmpty()) throw new AssertionError();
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
                if (!c.changes(prior).isEmpty()) throw new AssertionError("historical photos imported");
                prior.remove(4);
                prior.remove(3);
                java.util.List<Camera.Photo> fresh = c.changes(prior);
                if(fresh.size()!=1 || fresh.get(0).id!=4) throw new AssertionError("JPEG selection failed");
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
