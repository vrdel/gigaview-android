package org.gigaview.android;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** UI-owned block cache; only decoding/SQLite/HTTP run on workers. */
final class TileCache implements AutoCloseable {
    private static final class Entry {
        final Scene.Image image;
        final int level,x,y,epoch;
        TileBitmap tile;
        boolean running;
        long wanted,queued,retry;
        double priority;
        Entry(Scene.Image image,int level,int x,int y,int epoch) {
            this.image=image; this.level=level; this.x=x; this.y=y; this.epoch=epoch;
        }
    }
    private final Library library;
    private final Runnable redraw;
    private final Consumer<String> error;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService workers=Executors.newFixedThreadPool(3);
    private final IdentityHashMap<Scene.Image,Map<Long,Entry>> images=new IdentityHashMap<>();
    private final LinkedHashMap<Entry,Boolean> lru=new LinkedHashMap<>(64,.75f,true);
    private final PriorityQueue<Entry> queue=new PriorityQueue<>(Comparator.comparingDouble(e->e.priority));
    private final long budget;
    private long bytes,frame,lastError;
    private int epoch,active,background;
    private boolean closed;
    TileCache(Library library,long budget,Runnable redraw,Consumer<String> error) {
        this.library=library; this.budget=budget; this.redraw=redraw; this.error=error;
    }
    void begin(int color) {
        if(background!=color) { background=color; clear(); }
        frame++; queue.clear();
        if((frame&127)==0) {
            for(Map<Long,Entry> entries:images.values())
                entries.values().removeIf(e->e.tile==null&&!e.running&&e.wanted+120<frame);
        }
    }
    TileBitmap get(Scene.Image image,int level,int x,int y,double priority,boolean request) {
        Map<Long,Entry> entries=images.get(image);
        if(entries==null) {
            if(!request) return null;
            entries=new HashMap<>(); images.put(image,entries);
        }
        long key=Scene.tileKey(level,x,y);
        Entry e=entries.get(key);
        if(e==null) {
            if(!request) return null;
            e=new Entry(image,level,x,y,epoch); entries.put(key,e);
        }
        e.wanted=frame;
        if(e.tile!=null) { lru.get(e); return e.tile; }
        if(request&&!e.running&&e.queued!=frame&&SystemClock.uptimeMillis()>=e.retry) {
            e.queued=frame; e.priority=priority; queue.add(e);
        }
        return null;
    }
    TileBitmap ancestor(Scene.Image image,int level,int x,int y) {
        for(int parent=level+1;parent<=image.levelMax;parent++) {
            int delta=parent-level;
            TileBitmap tile=get(image,parent,x>>delta,y>>delta,0,false);
            if(tile!=null) return tile;
        }
        return null;
    }
    void end() {
        while(active<3&&!queue.isEmpty()&&!closed) {
            Entry e=queue.remove(); e.running=true; active++;
            int color=background;
            workers.execute(()->{
                TileBitmap result=null; String failure=null;
                try {
                    result=library.patch(e.image,e.level,e.x,e.y,color);
                    // Ask the renderer to prepare bitmap upload away from the gesture callback.
                    result.bitmap.prepareToDraw();
                } catch(Exception|OutOfMemoryError ex) { failure="Cannot load "+e.image.name+": "+ex.getMessage(); }
                TileBitmap tile=result; String message=failure;
                main.post(()->{
                    active--; e.running=false;
                    if(!closed&&e.epoch==epoch) {
                        if(tile!=null) {
                            // Keep recently decoded blocks even after they leave the viewport.
                            // Discarding these made back-and-forth panning repeatedly decode them.
                            e.tile=tile; bytes+=tile.bytes(); lru.put(e,true); trim();
                        } else {
                            e.retry=SystemClock.uptimeMillis()+3000;
                            if(SystemClock.uptimeMillis()-lastError>5000) { lastError=SystemClock.uptimeMillis(); error.accept(message); }
                        }
                    }
                    if(!closed) redraw.run();
                });
            });
        }
    }
    private void trim() {
        // Prefer evicting blocks outside the current viewport before touching visible content.
        for(int pass=0;pass<2&&bytes>budget;pass++) {
            Iterator<Entry> it=lru.keySet().iterator();
            while(bytes>budget&&it.hasNext()) {
                Entry e=it.next(); if(pass==0&&e.wanted==frame) continue;
                bytes-=e.tile.bytes(); e.tile=null; it.remove();
                Map<Long,Entry> entries=images.get(e.image);
                if(entries!=null) entries.remove(Scene.tileKey(e.level,e.x,e.y));
            }
        }
        // No recycle here: a submitted hardware frame can still reference an evicted bitmap.
    }
    void clear() { epoch++; images.clear(); lru.clear(); queue.clear(); bytes=0; redraw.run(); }
    long bytes() { return bytes; }
    int active() { return active; }
    @Override public void close() { closed=true; epoch++; workers.shutdownNow(); images.clear(); lru.clear(); queue.clear(); }
}
