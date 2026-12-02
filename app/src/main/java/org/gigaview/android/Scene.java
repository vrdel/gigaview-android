package org.gigaview.android;

import java.util.*;
import java.util.regex.Pattern;

/** Platform-independent workspace geometry, measured in physical display pixels. */
public final class Scene {
    public static final int TILE = 256;
    public static final class Image {
        public String id, name, path, revision = "";
        public int width, height, rawWidth, rawHeight, orientation = 1, levelMax;
        /** SQLite is read in larger blocks; remote protocol tiles remain 256 pixels. */
        public int tilePixels=TILE;
        public long mtime;
        public double x, y, w, h;
        public Image(String id, String name, String path, int width, int height) {
            if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid image dimensions");
            this.id=id; this.name=name; this.path=path;
            this.width=this.rawWidth=width; this.height=this.rawHeight=height;
            levelMax=maxLevel(width, height);
        }
    }
    public record Box(double x, double y, double w, double h) { }
    public record Tile(int level, int x, int y) { }
    /** Sampled-pixel rectangle, including a one-pixel filtering gutter. */
    public record Patch(int left,int top,int right,int bottom,int sample) {
        public int width() { return right-left; }
        public int height() { return bottom-top; }
    }
    public static Patch patch(Image i,int level,int x,int y) {
        int sample=1<<level;
        int width=(int)((i.rawWidth+(long)sample-1)/sample);
        int height=(int)((i.rawHeight+(long)sample-1)/sample);
        long left=(long)x*i.tilePixels,top=(long)y*i.tilePixels;
        return new Patch((int)Math.max(0,left-1),(int)Math.max(0,top-1),
            (int)Math.min(width,left+i.tilePixels+1),(int)Math.min(height,top+i.tilePixels+1),sample);
    }
    /** Layout rows are sorted by X, permitting viewport lookup without scanning the library. */
    public static int firstInRow(List<Image> images,int start,int end,double worldLeft) {
        int low=start,high=end;
        while(low<high) { int mid=(low+high)>>>1; Image i=images.get(mid);
            if(i.x+i.w<=worldLeft) low=mid+1; else high=mid;
        }
        return low;
    }
    public static int layoutColumns(int size,int requested) {
        return requested>0?requested:size>2?(int)Math.ceil(Math.sqrt(size)):2;
    }
    public static long tileKey(int level,int x,int y) {
        return ((long)level<<56)|((long)y<<28)|x;
    }
    public static final class Camera {
        public double scale=1, x, y;
        public double worldX(double screen) { return (screen-x)/scale; }
        public double worldY(double screen) { return (screen-y)/scale; }
        public void zoom(double factor, double px, double py) {
            double next=Math.max(1e-7, Math.min(1e4, scale*factor));
            factor=next/scale; x=px-(px-x)*factor; y=py-(py-y)*factor; scale=next;
        }
        public void fit(Box b, int width, int height, double padding) {
            scale=Math.max(1e-7, Math.min(Math.max(1,width-2*padding)/Math.max(1,b.w), Math.max(1,height-2*padding)/Math.max(1,b.h)));
            x=(width-b.w*scale)/2-b.x*scale; y=(height-b.h*scale)/2-b.y*scale;
        }
    }
    public static int maxLevel(int width, int height) {
        return Math.max(0, (int)Math.ceil(Math.log(Math.max(width,height)/256.0)/Math.log(2)));
    }
    public static List<Image> filterSort(List<Image> images, String query, String sort) {
        Pattern pattern=Pattern.compile(query, Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE);
        List<Image> result=new ArrayList<>();
        for (Image i: images) if (pattern.matcher(i.name).find()) result.add(i);
        Comparator<Image> c = switch (sort.split("-")[0]) {
            case "mtime" -> Comparator.comparingLong(i -> i.mtime);
            case "url" -> Comparator.comparing(i -> i.path, String.CASE_INSENSITIVE_ORDER);
            default -> Comparator.comparing(i -> i.name, String.CASE_INSENSITIVE_ORDER);
        };
        c=c.thenComparing(i -> i.path);
        result.sort(sort.endsWith("-reverse") ? c.reversed() : c);
        return result;
    }
    public static void layout(List<Image> images, int columns, double spacing) {
        columns=layoutColumns(images.size(),columns);
        double gap=40*spacing;
        for(int start=0,row=0; start<images.size(); start+=columns,row++) {
            int end=Math.min(start+columns, images.size()); double total=gap*(end-start-1);
            for(int j=start;j<end;j++) total+=images.get(j).width/(double)images.get(j).height*1000;
            double x=-total/2;
            for(int j=start;j<end;j++) {
                Image i=images.get(j); i.w=i.width/(double)i.height*1000; i.h=1000;
                i.x=x; i.y=row*(1000+gap); x+=i.w+gap;
            }
        }
    }
    public static Box bounds(List<Image> images) {
        if(images.isEmpty()) return new Box(0,0,1,1);
        double x=Double.POSITIVE_INFINITY,y=x,r=Double.NEGATIVE_INFINITY,b=r;
        for(Image i:images) { x=Math.min(x,i.x); y=Math.min(y,i.y); r=Math.max(r,i.x+i.w); b=Math.max(b,i.y+i.h); }
        return new Box(x,y,r-x,b-y);
    }
    public static int level(Image i, Camera camera) {
        return Math.min(i.levelMax, Math.max(0,(int)Math.floor(Math.log(1/(camera.scale*i.w/i.width))/Math.log(2))));
    }
    public static List<Tile> tiles(int width, int height, int level, Box pixels) {
        if(pixels.w<=0||pixels.h<=0||pixels.x>=width||pixels.y>=height||pixels.x+pixels.w<=0||pixels.y+pixels.h<=0) return Collections.emptyList();
        double step=256*Math.pow(2,level);
        int x0=Math.max(0,(int)Math.floor(pixels.x/step)), y0=Math.max(0,(int)Math.floor(pixels.y/step));
        int x1=(int)Math.min(Math.ceil(width/step),Math.ceil((pixels.x+pixels.w)/step));
        int y1=(int)Math.min(Math.ceil(height/step),Math.ceil((pixels.y+pixels.h)/step));
        List<Tile> out=new ArrayList<>();
        for(int y=y0;y<y1;y++) for(int x=x0;x<x1;x++) out.add(new Tile(level,x,y));
        return out;
    }
}
