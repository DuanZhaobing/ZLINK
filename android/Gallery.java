package dev.zlink;

import java.util.*;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/** UI-thread state. One connection owns the decoded cache. Null on the page means
 * that a thumbnail was unavailable, so don't try it on every screen repaint. */
final class Gallery<T> {
    private final int byteLimit, itemLimit;
    private final ToIntFunction<T> weight;
    private final LinkedHashMap<Camera.Photo,T> cache=new LinkedHashMap<>(16,.75f,true);
    private final Map<Camera.Photo,T> loaded=new HashMap<>();
    private List<Camera.Photo> page=Collections.emptyList();
    private int epoch, bytes, hits, unavailable;

    Gallery(int byteLimit, int itemLimit, ToIntFunction<T> weight) {
        if(byteLimit<=0 || itemLimit<=0) throw new IllegalArgumentException();
        this.byteLimit=byteLimit;
        this.itemLimit=itemLimit;
        this.weight=weight;
    }

    static final class Request<T> {
        final int epoch;
        final Camera.Photo photo;
        final T cached;
        Request(int epoch, Camera.Photo photo, T cached) {
            this.epoch=epoch;
            this.photo=photo;
            this.cached=cached;
        }
    }

    void show(List<Camera.Photo> photos) {
        epoch++;
        loaded.clear();
        page=photos;
    }

    // Limit work to the current format, preferring tiles currently on screen.
    Request<T> next(Camera.Format format, Predicate<Camera.Photo> visible) {
        Camera.Photo first=null;
        for(Camera.Photo p:page) {
            if(!format.includes(p) || loaded.containsKey(p)) continue;
            if(first==null) first=p;
            if(visible.test(p)) { first=p; break; }
        }
        return first==null?null:new Request<>(epoch,first,cache.get(first));
    }

    boolean complete(Request<T> request, T image) {
        if(epoch!=request.epoch || loaded.containsKey(request.photo)) return false;
        if(request.cached!=null) { image=request.cached; hits++; }
        loaded.put(request.photo,image);
        if(image==null) { unavailable++; return true; }
        if(request.cached==null) {
            int size=weight.applyAsInt(image);
            if(size<=0 || size>byteLimit) return true;
            Iterator<T> oldest=cache.values().iterator();
            while(bytes>byteLimit-size || cache.size()>=itemLimit) {
                bytes-=weight.applyAsInt(oldest.next());
                oldest.remove();
            }
            cache.put(request.photo,image);
            bytes+=size;
        }
        return true;
    }

    T image(Camera.Photo photo) { return loaded.get(photo); }
    boolean loaded(Camera.Photo photo) { return loaded.containsKey(photo); }
    void trim() { cache.clear(); bytes=0; }
    void reset() {
        show(Collections.emptyList());
        trim();
        hits=unavailable=0;
    }
    String metrics() {
        return String.format(Locale.ROOT,"解码缓存 · %d 张 · %.1f MiB · 命中 %d · 缺图 %d",
            cache.size(),bytes/1048576.0,hits,unavailable);
    }

    // Keep selection order for multi-page batches and avoid summing every photo
    // on every tap. AbstractSet's bulk operations also use iterator.remove().
    static final class Selection extends AbstractSet<Camera.Photo> {
        private final Set<Camera.Photo> items=new LinkedHashSet<>();
        private long bytes;
        long bytes() { return bytes; }
        @Override public int size() { return items.size(); }
        @Override public boolean contains(Object item) { return items.contains(item); }
        @Override public boolean add(Camera.Photo item) {
            if(!items.add(item)) return false;
            bytes+=item.size;
            return true;
        }
        @Override public boolean remove(Object item) {
            if(!items.remove(item)) return false;
            bytes-=((Camera.Photo)item).size;
            return true;
        }
        @Override public void clear() { items.clear(); bytes=0; }
        @Override public Iterator<Camera.Photo> iterator() {
            Iterator<Camera.Photo> source=items.iterator();
            return new Iterator<Camera.Photo>() {
                Camera.Photo current;
                public boolean hasNext() { return source.hasNext(); }
                public Camera.Photo next() { return current=source.next(); }
                public void remove() { source.remove(); bytes-=current.size; }
            };
        }
    }

    static final class Review {
        final List<Camera.Photo> photos;
        final boolean[] keep;
        Review(Selection selection) {
            photos=new ArrayList<>(selection);
            keep=new boolean[photos.size()];
            Arrays.fill(keep,true);
        }
        void apply(Selection selection) {
            for(int i=0;i<photos.size();i++) if(!keep[i]) selection.remove(photos.get(i));
        }
    }
}
