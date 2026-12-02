package org.gigaview.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.*;
import android.media.ExifInterface;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Read-only sources. Only explicitly picked documents and configured HTTP servers are opened. */
final class Library implements Closeable {
    interface Source {
        Bitmap tile(int level,int x,int y) throws Exception;
        default TileBitmap patch(Scene.Image image,int level,int x,int y,int background) throws Exception {
            Bitmap bitmap=tile(level,x,y);
            // Flatten alpha once on a worker, rather than clearing every tile during drawing.
            if(bitmap.hasAlpha()) {
                Bitmap opaque=Bitmap.createBitmap(bitmap.getWidth(),bitmap.getHeight(),Bitmap.Config.ARGB_8888);
                opaque.eraseColor(background); new Canvas(opaque).drawBitmap(bitmap,0,0,null);
                bitmap.recycle(); bitmap=opaque;
            }
            bitmap.setHasAlpha(false);
            return new TileBitmap(bitmap,new Scene.Patch(x*256,y*256,x*256+bitmap.getWidth(),y*256+bitmap.getHeight(),1<<level));
        }
    }
    record Result(List<Scene.Image> images, int skipped, JSONObject options) { }
    private final ContentResolver resolver;
    private final File directory;
    private final Map<String,Source> sources=new ConcurrentHashMap<>();
    private final Map<String,Database> databases=new HashMap<>();
    private final DecodedTiles decodedTiles=new DecodedTiles();
    private final LinkedHashMap<String,BitmapRegionDecoder> decoders=new LinkedHashMap<>(8,.75f,true);
    private volatile boolean closed;
    Library(ContentResolver resolver,File directory) { this.resolver=resolver; this.directory=directory; }

    synchronized Result open(JSONObject spec, boolean refresh) throws Exception {
        if(closed) throw new IOException("Library closed");
        String kind=spec.getString("kind"), value=spec.getString("uri");
        List<Scene.Image> out=new ArrayList<>(); int skipped=0;
        if(kind.equals("server")) {
            String base=serverUrl(value);
            JSONObject manifest;
            try(InputStream in=http(base+"/api/images"+(refresh?"?refresh=1":""))) {
                manifest=new JSONObject(new String(readLimited(in,16*1024*1024),java.nio.charset.StandardCharsets.UTF_8));
            }
            JSONArray images=manifest.getJSONArray("images");
            for(int j=0;j<images.length();j++) {
                JSONObject item=images.getJSONObject(j); String remoteId=item.getString("id");
                String id="http:"+base+":"+remoteId;
                Scene.Image i=new Scene.Image(id,item.getString("name"),item.getString("path"),item.getInt("width"),item.getInt("height"));
                i.revision=item.optString("revision"); i.mtime=item.optLong("mtime"); i.levelMax=item.optInt("levelMax",i.levelMax);
                if(i.levelMax<0 || i.levelMax>30) throw new IOException("Invalid pyramid level");
                String prefix=base+"/api/tile/"+Uri.encode(remoteId)+"/";
                String revision=i.revision;
                sources.put(id,(level,x,y)->{ try(InputStream in=http(prefix+level+"/"+x+"/"+y+"?v="+Uri.encode(revision))) {
                    byte[] data=readLimited(in,4*1024*1024); return decodeTile(data);
                }});
                out.add(i);
            }
            Set<String> live=new HashSet<>(); for(Scene.Image i:out) live.add(i.id);
            sources.keySet().removeIf(key->key.startsWith("http:"+base+":")&&!live.contains(key));
            return new Result(out,0,manifest.optJSONObject("options"));
        }
        Uri uri=Uri.parse(value);
        if(kind.equals("database")) {
            String snapshot=spec.optString("snapshot");
            if(snapshot.isEmpty()) { snapshot=UUID.randomUUID()+".sqlite3"; spec.put("snapshot",snapshot); }
            if(!snapshot.matches("[a-zA-Z0-9-]+\\.sqlite3")) throw new IOException("Invalid snapshot name");
            File file=new File(directory,snapshot);
            if(refresh || !file.isFile()) {
                File temp=new File(directory,snapshot+".tmp");
                try {
                    try(InputStream in=resolver.openInputStream(uri); OutputStream target=new FileOutputStream(temp)) {
                        if(in==null) throw new IOException("Cannot open database");
                        byte[] buffer=new byte[65536]; int n;
                        while((n=in.read(buffer))!=-1) { if(closed) throw new IOException("Library closed"); target.write(buffer,0,n); }
                    }
                    // Validate before replacing a previously working snapshot.
                    try(SQLiteDatabase check=SQLiteDatabase.openDatabase(temp.getPath(),null,SQLiteDatabase.OPEN_READONLY);
                        Cursor c=check.rawQuery("SELECT count(*) FROM files",null)) { c.moveToFirst(); }
                    if(!temp.renameTo(file)) throw new IOException("Cannot save database snapshot");
                } finally { temp.delete(); }
            }
            Database db=new Database(file,decodedTiles); Database previous=databases.put(value,db); if(previous!=null) previous.close();
            String fid=db.legacy?"fileid":"file_id", mtime=db.legacy?"mtime":"mtime_ns";
            try(Cursor c=db.db.rawQuery("SELECT f.*, (SELECT MAX(scale) FROM tiles t WHERE t."+fid+"=f."+fid+") AS last_level FROM files f WHERE EXISTS (SELECT 1 FROM tiles t WHERE t."+fid+"=f."+fid+")",null)) {
                while(c.moveToNext()) {
                    long key=c.getLong(c.getColumnIndexOrThrow(fid));
                    String path=c.getString(c.getColumnIndexOrThrow("url"));
                    String name=Uri.parse(path).getLastPathSegment(); if(name==null) name=path;
                    String id="db:"+value+":"+key;
                    Scene.Image i=new Scene.Image(id,name,path,c.getInt(c.getColumnIndexOrThrow("width")),c.getInt(c.getColumnIndexOrThrow("height")));
                    i.mtime=(long)(c.getDouble(c.getColumnIndexOrThrow(mtime))*(db.legacy?1000:1e-6));
                    i.levelMax=c.getInt(c.getColumnIndexOrThrow("last_level"));
                    if(i.levelMax<0 || i.levelMax>30) { skipped++; continue; }
                    i.revision=Long.toString(file.lastModified());
                    i.tilePixels=1024;
                    sources.put(id,new Source() {
                        public Bitmap tile(int level,int x,int y) throws Exception { return db.tile(key,level,x,y); }
                        public TileBitmap patch(Scene.Image image,int level,int x,int y,int background) throws Exception {
                            return db.patch(key,image,level,x,y,background);
                        }
                    }); out.add(i);
                }
            }
        } else {
            List<Uri> uris=new ArrayList<>();
            if(kind.equals("folder")) collect(uri,DocumentsContract.getTreeDocumentId(uri),uris,new HashSet<>());
            else uris.add(uri);
            for(Uri item:uris) {
                if(closed) throw new IOException("Library closed");
                try { out.add(local(item)); } catch(IOException|RuntimeException e) { skipped++; }
            }
        }
        return new Result(out,skipped,null);
    }
    private void collect(Uri tree,String parent,List<Uri> out,Set<String> seen) throws IOException {
        if(!seen.add(parent)) return;
        if(closed) throw new IOException("Library closed");
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,parent);
        try(Cursor c=resolver.query(children,new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_MIME_TYPE,DocumentsContract.Document.COLUMN_DISPLAY_NAME},null,null,null)) {
            if(c==null) throw new IOException("Folder provider returned no listing");
            while(c.moveToNext()) {
                String id=c.getString(0),mime=c.getString(1),name=c.getString(2);
                if(DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) collect(tree,id,out,seen);
                else if((mime!=null&&mime.startsWith("image/")) || (name!=null&&name.matches("(?i).*\\.(jpg|jpeg|png|webp|heic|heif|avif)$"))) out.add(DocumentsContract.buildDocumentUriUsingTree(tree,id));
            }
        }
    }
    private Scene.Image local(Uri uri) throws IOException {
        String name=uri.getLastPathSegment(); long modified=0;
        try(Cursor c=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME,DocumentsContract.Document.COLUMN_LAST_MODIFIED},null,null,null)) {
            if(c!=null&&c.moveToFirst()) { name=c.getString(0); modified=c.getLong(1); }
        } catch(RuntimeException ignored) { /* Some share providers expose no metadata. */ }
        BitmapFactory.Options bounds=new BitmapFactory.Options(); bounds.inJustDecodeBounds=true;
        try(InputStream in=resolver.openInputStream(uri)) { BitmapFactory.decodeStream(in,null,bounds); }
        if(bounds.outWidth<=0 || bounds.outHeight<=0) throw new IOException("Unsupported image");
        int orientation=1;
        try(InputStream in=resolver.openInputStream(uri)) { orientation=new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION,1); }
        catch(IOException|RuntimeException ignored) { }
        if(orientation<1||orientation>8) orientation=1;
        // Verify tiled decoding support before adding to the workspace.
        synchronized(decoders) { decoder(uri); }
        boolean swap=orientation>=5;
        Scene.Image image=new Scene.Image(uri.toString(),name==null?"Image":name,uri.toString(),swap?bounds.outHeight:bounds.outWidth,swap?bounds.outWidth:bounds.outHeight);
        image.rawWidth=bounds.outWidth; image.rawHeight=bounds.outHeight; image.orientation=orientation;
        image.mtime=modified; image.revision=Long.toString(modified);
        sources.put(image.id,(level,x,y)->localTile(uri,image.rawWidth,image.rawHeight,level,x,y));
        return image;
    }
    @SuppressWarnings("deprecation")
    private BitmapRegionDecoder decoder(Uri uri) throws IOException {
        if(closed) throw new IOException("Library closed");
        String key=uri.toString(); BitmapRegionDecoder d=decoders.get(key);
        if(d==null) {
            try(InputStream in=resolver.openInputStream(uri)) { d=BitmapRegionDecoder.newInstance(in,false); }
            if(d==null) throw new IOException("Image cannot be decoded in tiles");
            decoders.put(key,d);
            while(decoders.size()>4) { Iterator<BitmapRegionDecoder> it=decoders.values().iterator(); BitmapRegionDecoder old=it.next(); it.remove(); old.recycle(); }
        }
        return d;
    }
    private Bitmap localTile(Uri uri,int width,int height,int level,int x,int y) throws IOException {
        synchronized(decoders) {
            long step=256L<<level, left=x*step, top=y*step;
            Rect rect=new Rect((int)left,(int)top,(int)Math.min(width,left+step),(int)Math.min(height,top+step));
            BitmapFactory.Options opts=new BitmapFactory.Options(); opts.inSampleSize=1<<level; opts.inPreferredConfig=Bitmap.Config.ARGB_8888;
            Bitmap bitmap=decoder(uri).decodeRegion(rect,opts);
            if(bitmap==null) throw new IOException("Tile decode failed"); return bitmap;
        }
    }
    Bitmap tile(Scene.Image image,int level,int x,int y) throws Exception {
        Source source=sources.get(image.id); if(source==null || closed) throw new IOException("Image source unavailable");
        return source.tile(level,x,y);
    }
    TileBitmap patch(Scene.Image image,int level,int x,int y,int background) throws Exception {
        Source source=sources.get(image.id); if(source==null||closed) throw new IOException("Image source unavailable");
        return source.patch(image,level,x,y,background);
    }
    static String serverUrl(String text) throws IOException {
        URI uri;
        try { uri=new URI(text.trim()); } catch(URISyntaxException e) { throw new IOException("Invalid server URL"); }
        if(!("http".equals(uri.getScheme())||"https".equals(uri.getScheme())) || uri.getHost()==null || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null)
            throw new IOException("Enter an http:// or https:// server URL");
        return uri.toString().replaceAll("/+$","");
    }
    private static InputStream http(String url) throws IOException {
        HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(12000); c.setInstanceFollowRedirects(false);
        try {
            if(c.getResponseCode()!=200) throw new IOException("Server returned HTTP "+c.getResponseCode());
            return new FilterInputStream(c.getInputStream()) { @Override public void close() throws IOException { try { super.close(); } finally { c.disconnect(); } } };
        } catch(IOException e) { c.disconnect(); throw e; }
    }
    private static byte[] readLimited(InputStream in,int max) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream(); byte[] buffer=new byte[16384]; int n;
        while((n=in.read(buffer))!=-1) { if(out.size()+n>max) throw new IOException("Server response too large"); out.write(buffer,0,n); }
        return out.toByteArray();
    }
    private static Bitmap decodeTile(byte[] data) throws IOException {
        BitmapFactory.Options bounds=new BitmapFactory.Options(); bounds.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(data,0,data.length,bounds);
        if(bounds.outWidth<1||bounds.outHeight<1||bounds.outWidth>256||bounds.outHeight>256) throw new IOException("Invalid tile dimensions");
        Bitmap b=BitmapFactory.decodeByteArray(data,0,data.length); if(b==null) throw new IOException("Invalid tile image"); return b;
    }
    /** Small CPU-side tile cache shares border pixels between adjacent assembled blocks. */
    private static final class DecodedTiles {
        private record Key(Database database,long image,int level,int x,int y) { }
        private final LinkedHashMap<Key,Bitmap> bitmaps=new LinkedHashMap<>(64,.75f,true);
        private long bytes;
        Bitmap decode(Database db,long image,int level,int x,int y,byte[] blob) throws IOException {
            Key key=new Key(db,image,level,x,y);
            synchronized(this) { Bitmap hit=bitmaps.get(key); if(hit!=null) return hit; }
            Bitmap bitmap=decodeTile(blob);
            synchronized(this) {
                Bitmap hit=bitmaps.get(key); if(hit!=null) return hit;
                bitmaps.put(key,bitmap); bytes+=bitmap.getAllocationByteCount();
                Iterator<Bitmap> it=bitmaps.values().iterator();
                while(bytes>(8L<<20)&&it.hasNext()) { bytes-=it.next().getAllocationByteCount(); it.remove(); }
            }
            return bitmap;
        }
        synchronized void clear() { bitmaps.clear(); bytes=0; }
    }
    private static final class Database implements Closeable {
        final SQLiteDatabase db; final boolean legacy;
        final DecodedTiles decoded;
        Database(File file,DecodedTiles decoded) {
            this.decoded=decoded;
            db=SQLiteDatabase.openDatabase(file.getPath(),null,SQLiteDatabase.OPEN_READONLY);
            boolean old=false;
            try(Cursor c=db.rawQuery("PRAGMA table_info(files)",null)) { while(c.moveToNext()) if("fileid".equals(c.getString(1))) old=true; }
            legacy=old;
        }
        synchronized Bitmap tile(long id,int level,int x,int y) throws IOException {
            String fid=legacy?"fileid":"file_id",blob=legacy?"data":"jpeg_bytes";
            try(Cursor c=db.rawQuery("SELECT "+blob+" FROM tiles WHERE "+fid+"=? AND scale=? AND x=? AND y=?",new String[]{""+id,""+level,""+x,""+y})) {
                if(!c.moveToFirst()) throw new IOException("Tile not prepared"); return decodeTile(c.getBlob(0));
            }
        }
        TileBitmap patch(long id,Scene.Image image,int level,int x,int y,int background) throws IOException {
            Scene.Patch patch=Scene.patch(image,level,x,y);
            if(patch.width()<=0||patch.height()<=0) throw new IOException("Block outside image");
            Bitmap output=Bitmap.createBitmap(patch.width(),patch.height(),Bitmap.Config.ARGB_8888);
            output.eraseColor(background);
            Canvas canvas=new Canvas(output); Paint paint=new Paint();
            paint.setFilterBitmap(false); paint.setAntiAlias(false);
            String fid=legacy?"fileid":"file_id",blob=legacy?"data":"jpeg_bytes";
            // Copy encoded bytes under the DB lock; JPEG decoding is outside it, allowing workers to overlap.
            List<byte[]> blobs=new ArrayList<>(); List<Integer> positions=new ArrayList<>();
            int firstX=patch.left()/256,lastX=(patch.right()-1)/256;
            String[] args=new String[4+lastX-firstX+1];
            args[0]=""+id; args[1]=""+level;
            for(int column=firstX;column<=lastX;column++) args[2+column-firstX]=""+column;
            args[args.length-2]=""+(patch.top()/256); args[args.length-1]=""+((patch.bottom()-1)/256);
            // Equality on X lets the (image,scale,x,y) primary key bound Y separately
            // for each column. An X range otherwise scans whole columns of tall images.
            String columns=String.join(",",Collections.nCopies(lastX-firstX+1,"?"));
            synchronized(this) {
                try(Cursor c=db.rawQuery("SELECT x,y,"+blob+" FROM tiles WHERE "+fid+"=? AND scale=? AND x IN ("+columns+") AND y>=? AND y<=?",args)) {
                    while(c.moveToNext()) { positions.add(c.getInt(0)); positions.add(c.getInt(1)); blobs.add(c.getBlob(2)); }
                }
            }
            if(blobs.isEmpty()) { output.recycle(); throw new IOException("Tiles not prepared"); }
            for(int j=0;j<blobs.size();j++) {
                Bitmap tile=decoded.decode(this,id,level,positions.get(j*2),positions.get(j*2+1),blobs.get(j));
                canvas.drawBitmap(tile,positions.get(j*2)*256-patch.left(),positions.get(j*2+1)*256-patch.top(),paint);
            }
            int expected=((patch.right()-1)/256-patch.left()/256+1)*((patch.bottom()-1)/256-patch.top()/256+1);
            Scene.Box[] coverage=null;
            if(blobs.size()!=expected) {
                // Sparse/partly prepared caches still display all existing leaves.
                // The renderer fills holes from an ancestor rather than hiding the whole block.
                coverage=new Scene.Box[blobs.size()];
                for(int j=0;j<blobs.size();j++) coverage[j]=new Scene.Box(positions.get(j*2)*256.0,positions.get(j*2+1)*256.0,256,256);
            }
            output.setHasAlpha(false);
            return new TileBitmap(output,patch,coverage);
        }
        public synchronized void close() { db.close(); }
    }
    synchronized void reset() {
        synchronized(decoders) { for(BitmapRegionDecoder d:decoders.values()) d.recycle(); decoders.clear(); }
        for(Database db:databases.values()) db.close(); databases.clear(); sources.clear();
        decodedTiles.clear();
    }
    @Override public synchronized void close() { closed=true; reset(); }
}
