package org.gigaview.android;

import android.app.Instrumentation;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.*;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONObject;
import java.io.*;
import java.nio.file.Files;
import java.util.*;

/** Device tests using the platform runner API, without third-party test dependencies. */
public final class ViewerInstrumentation extends Instrumentation {
    private int checks;
    private int current,failures;
    private interface DeviceTest { void run() throws Exception; }
    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }
    @Override public void onStart() {
        Bundle result=new Bundle();
        runTest("coreGeometry",()->SceneTest.main(new String[0]));
        runTest("localImages",this::localImages);
        runTest("databases",this::databases);
        runTest("orientations",this::orientations);
        runTest("sqliteBlocks",this::sqliteBlocks);
        runTest("fractionalTileEdges",this::fractionalTileEdges);
        result.putString("stream","\nRan 6 tests, "+checks+" device checks; "+failures+" failures.\n");
        finish(-1,result);
    }
    private void runTest(String name,DeviceTest test) {
        Bundle status=new Bundle(); status.putString("id","GigaView"); status.putInt("numtests",6); status.putInt("current",++current);
        status.putString("class",getClass().getName()); status.putString("test",name); sendStatus(1,status);
        try { test.run(); status.putString("stream","."); sendStatus(0,status); }
        catch(Throwable e) {
            failures++;
            StringWriter message=new StringWriter(); e.printStackTrace(new PrintWriter(message));
            status.putString("stream",message.toString()); status.putString("stack",message.toString()); sendStatus(-2,status);
        }
    }
    private void check(boolean value,String name) { checks++; if(!value) throw new AssertionError(name); }
    private JSONObject spec(String kind,File file) throws Exception { return new JSONObject().put("kind",kind).put("uri",Uri.fromFile(file).toString()); }
    private File directory() throws Exception { return Files.createTempDirectory(getTargetContext().getCacheDir().toPath(),"viewer-test-").toFile(); }
    private byte[] jpeg(int width,int height) {
        Bitmap bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888); bitmap.eraseColor(Color.GREEN);
        ByteArrayOutputStream data=new ByteArrayOutputStream(); bitmap.compress(Bitmap.CompressFormat.JPEG,90,data); bitmap.recycle(); return data.toByteArray();
    }
    private void localImages() throws Exception {
        Context context=getTargetContext(); File dir=directory(),file=new File(dir,"oriented.jpg");
        try(Library library=new Library(context.getContentResolver(),dir)) {
            Files.write(file.toPath(),jpeg(513,300));
            ExifInterface exif=new ExifInterface(file.getPath()); exif.setAttribute(ExifInterface.TAG_ORIENTATION,"6"); exif.saveAttributes();
            Library.Result result=library.open(spec("file",file),false);
            check(result.images().size()==1,"local image opens"); Scene.Image image=result.images().get(0);
            check(image.width==300&&image.height==513,"EXIF oriented dimensions");
            check(image.rawWidth==513&&image.rawHeight==300,"raw dimensions preserved");
            Bitmap corner=library.tile(image,0,2,1);
            check(corner.getWidth()==1&&corner.getHeight()==44,"partial edge tile"); corner.recycle();
            Bitmap coarse=library.tile(image,2,0,0);
            check(coarse.getWidth()<=256&&coarse.getHeight()<=256,"coarse tile bounded"); coarse.recycle();
            File png=new File(dir,"alpha.png"); Bitmap alpha=Bitmap.createBitmap(20,30,Bitmap.Config.ARGB_8888); alpha.eraseColor(Color.TRANSPARENT);
            try(OutputStream out=new FileOutputStream(png)) { alpha.compress(Bitmap.CompressFormat.PNG,100,out); } alpha.recycle();
            Scene.Image transparent=library.open(spec("file",png),false).images().get(0);
            Bitmap tile=library.tile(transparent,0,0,0); check(Color.alpha(tile.getPixel(0,0))==0,"PNG alpha retained"); tile.recycle();
        } finally { remove(dir); }
    }
    private void databases() throws Exception {
        for(boolean legacy:new boolean[]{false,true}) {
            File dir=directory(),file=new File(dir,"source.sqlite3");
            String fid=legacy?"fileid":"file_id",mtime=legacy?"mtime":"mtime_ns",blob=legacy?"data":"jpeg_bytes";
            try(SQLiteDatabase db=SQLiteDatabase.openOrCreateDatabase(file,null)) {
                db.execSQL("CREATE TABLE files ("+fid+" INTEGER PRIMARY KEY, url TEXT, width INTEGER, height INTEGER, "+mtime+" INTEGER)");
                db.execSQL("CREATE TABLE tiles ("+fid+" INTEGER, scale INTEGER, x INTEGER, y INTEGER, "+blob+" BLOB)");
                db.execSQL("INSERT INTO files VALUES (7,'/photos/green.jpg',256,256,1000)");
                db.execSQL("INSERT INTO tiles VALUES (7,0,0,0,?)",new Object[]{jpeg(256,256)});
            }
            byte[] original=Files.readAllBytes(file.toPath());
            try(Library library=new Library(getTargetContext().getContentResolver(),dir)) {
                JSONObject spec=spec("database",file); Library.Result result=library.open(spec,false);
                check(result.images().size()==1,"database images "+legacy);
                Scene.Image image=result.images().get(0); check(image.name.equals("green.jpg"),"database filename "+legacy);
                Bitmap tile=library.tile(image,0,0,0); check(tile.getWidth()==256&&Color.green(tile.getPixel(0,0))>200,"database tile "+legacy); tile.recycle();
                check(Arrays.equals(original,Files.readAllBytes(file.toPath())),"original database unchanged "+legacy);
                file.delete(); check(library.open(spec,false).images().size()==1,"private snapshot works without source "+legacy);
            } finally { remove(dir); }
        }
    }
    private void orientations() {
        for(int orientation=1;orientation<=8;orientation++) {
            Scene.Image image=new Scene.Image("test","test","test",513,300); image.orientation=orientation;
            Matrix matrix=WorkspaceView.orientation(image); RectF bounds=new RectF(0,0,513,300); matrix.mapRect(bounds);
            check(bounds.left==0&&bounds.top==0,"orientation origin "+orientation);
            check(bounds.width()==(orientation>=5?300:513)&&bounds.height()==(orientation>=5?513:300),"orientation bounds "+orientation);
            float[] point={13,27}; matrix.mapPoints(point); Matrix inverse=new Matrix(); matrix.invert(inverse); inverse.mapPoints(point);
            check(Math.abs(point[0]-13)<.001&&Math.abs(point[1]-27)<.001,"orientation inverse "+orientation);
        }
    }
    private void sqliteBlocks() throws Exception {
        for(boolean legacy:new boolean[]{false,true}) {
            File dir=directory(),file=new File(dir,"blocks.sqlite3");
            String fid=legacy?"fileid":"file_id",mtime=legacy?"mtime":"mtime_ns",blob=legacy?"data":"jpeg_bytes";
            try(SQLiteDatabase db=SQLiteDatabase.openOrCreateDatabase(file,null)) {
                db.execSQL("CREATE TABLE files ("+fid+" INTEGER PRIMARY KEY, url TEXT, width INTEGER, height INTEGER, "+mtime+" INTEGER)");
                db.execSQL("CREATE TABLE tiles ("+fid+" INTEGER, scale INTEGER, x INTEGER, y INTEGER, "+blob+" BLOB)");
                db.execSQL("INSERT INTO files VALUES (1,'blocks.png',2051,1030,1000)");
                for(int y=0;y<5;y++) for(int x=0;x<9;x++) {
                    Bitmap tile=Bitmap.createBitmap(Math.min(256,2051-x*256),Math.min(256,1030-y*256),Bitmap.Config.ARGB_8888);
                    tile.eraseColor(Color.rgb(x*27,y*47,90)); ByteArrayOutputStream data=new ByteArrayOutputStream();
                    tile.compress(Bitmap.CompressFormat.PNG,100,data); tile.recycle();
                    db.execSQL("INSERT INTO tiles VALUES (1,0,?,?,?)",new Object[]{x,y,data.toByteArray()});
                }
            }
            try(Library library=new Library(getTargetContext().getContentResolver(),dir)) {
                Scene.Image image=library.open(spec("database",file),false).images().get(0);
                check(image.tilePixels==1024,"SQLite block dimensions "+legacy);
                TileBitmap first=library.patch(image,0,0,0,Color.MAGENTA),next=library.patch(image,0,1,0,Color.MAGENTA);
                check(first.bitmap.getWidth()==1025&&next.bitmap.getWidth()==1026,"filter gutters allocated "+legacy);
                check(first.bitmap.getPixel(1024,30)==next.bitmap.getPixel(1,30),"right gutter contains actual neighboring tile "+legacy);
                check(first.bitmap.getPixel(1023,30)==next.bitmap.getPixel(0,30),"left gutter contains actual neighboring tile "+legacy);
                check(next.bitmap.getPixel(1,30)==Color.rgb(108,0,90),"block pixels align without scaling "+legacy);
                TileBitmap edge=library.patch(image,0,2,1,Color.MAGENTA);
                check(edge.bitmap.getWidth()==4&&edge.bitmap.getHeight()==7,"partial block edge retained "+legacy);
                check(edge.bitmap.getPixel(3,6)==Color.rgb(216,188,90),"partial original tile reaches final pixel "+legacy);
                first.bitmap.recycle(); next.bitmap.recycle(); edge.bitmap.recycle();
                try(SQLiteDatabase db=SQLiteDatabase.openDatabase(file.getPath(),null,SQLiteDatabase.OPEN_READWRITE)) {
                    db.execSQL("DELETE FROM tiles WHERE x=4 AND y=0");
                }
                library.reset();
                Scene.Image partial=library.open(spec("database",file),true).images().get(0);
                TileBitmap sparse=library.patch(partial,0,1,0,Color.MAGENTA);
                check(sparse.coverage!=null,"sparse cache retains valid regions "+legacy);
                check(sparse.bitmap.getPixel(300,30)==Color.rgb(135,0,90),"missing leaf does not discard other leaves "+legacy);
                sparse.bitmap.recycle();
            } finally { remove(dir); }
        }
    }
    private void fractionalTileEdges() {
        Bitmap left=Bitmap.createBitmap(1025,256,Bitmap.Config.ARGB_8888); left.eraseColor(Color.RED);
        Bitmap right=Bitmap.createBitmap(1025,256,Bitmap.Config.ARGB_8888); right.eraseColor(Color.BLUE);
        Paint solid=new Paint(); solid.setColor(Color.BLUE); new Canvas(left).drawRect(1024,0,1025,256,solid);
        solid.setColor(Color.RED); new Canvas(right).drawRect(0,0,1,256,solid);
        TileBitmap a=new TileBitmap(left,new Scene.Patch(0,0,1025,256,1));
        TileBitmap b=new TileBitmap(right,new Scene.Patch(1023,0,2048,256,1));
        Paint filtered=new Paint(Paint.FILTER_BITMAP_FLAG); filtered.setAntiAlias(false);
        for(int orientation=1;orientation<=8;orientation++) for(float scale:new float[]{.37f,.83f,1.13f}) {
            Scene.Image image=new Scene.Image("seam","seam","seam",2048,256); image.orientation=orientation;
            Matrix transform=WorkspaceView.orientation(image); transform.postScale(scale,scale); transform.postTranslate(7.37f,11.19f);
            Bitmap screen=Bitmap.createBitmap(2400,2400,Bitmap.Config.ARGB_8888); screen.eraseColor(Color.GREEN);
            Canvas canvas=new Canvas(screen); RectF clip=new RectF(); Matrix matrix=new Matrix();
            WorkspaceView.drawBlock(canvas,a,transform,new RectF(0,0,1024,256),clip,matrix,filtered);
            WorkspaceView.drawBlock(canvas,b,transform,new RectF(1024,0,2048,256),clip,matrix,filtered);
            for(float y:new float[]{32,128,224}) {
                float[] seam={1024,y}; transform.mapPoints(seam);
                for(int dy=-2;dy<=2;dy++) for(int dx=-2;dx<=2;dx++) {
                    int color=screen.getPixel((int)seam[0]+dx,(int)seam[1]+dy);
                    check(Color.green(color)==0&&Color.alpha(color)==255,"no background seam at fractional scale / EXIF "+orientation);
                }
            }
            screen.recycle();
        }
        Bitmap partial=Bitmap.createBitmap(1100,300,Bitmap.Config.ARGB_8888); partial.eraseColor(Color.GREEN);
        TileBitmap sparse=new TileBitmap(left,a.patch,new Scene.Box[]{new Scene.Box(0,0,512,256)});
        Matrix transform=new Matrix(); transform.postTranslate(7.37f,11.19f);
        WorkspaceView.drawBlock(new Canvas(partial),sparse,transform,new RectF(0,0,1024,256),new RectF(),new Matrix(),filtered);
        check(partial.getPixel(100,100)==Color.RED,"sparse block draws prepared region");
        check(partial.getPixel(700,100)==Color.GREEN,"sparse block leaves ancestor/background intact in hole");
        partial.recycle(); left.recycle(); right.recycle();
    }
    private void remove(File file) { File[] children=file.listFiles(); if(children!=null) for(File child:children) remove(child); file.delete(); }
}
