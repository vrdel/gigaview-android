package org.gigaview.android;

import java.util.*;
import java.util.regex.PatternSyntaxException;

/** Dependency-free behavioral tests, also executable without an Android SDK. */
public final class SceneTest {
    private static int checks;
    private static void check(boolean value,String name) { checks++; if(!value) throw new AssertionError(name); }
    private static void near(double a,double b,String name) { check(Math.abs(a-b)<1e-7,name+": "+a+" != "+b); }
    private static Scene.Image image(String name,int w,int h) { return new Scene.Image(name,name,"/images/"+name,w,h); }
    public static void main(String[] args) {
        Scene.Camera camera=new Scene.Camera(); camera.x=15; camera.y=-30; camera.scale=.7;
        double x=camera.worldX(170),y=camera.worldY(83);
        camera.zoom(2.5,170,83); near(camera.worldX(170),x,"zoom anchors x"); near(camera.worldY(83),y,"zoom anchors y");
        camera.zoom(1e100,170,83); near(camera.scale,1e4,"upper zoom bound");
        camera.zoom(1e-100,170,83); near(camera.scale,1e-7,"lower zoom bound");
        camera.fit(new Scene.Box(-500,100,1000,500),1200,800,40);
        near(camera.scale,1.12,"fit scale"); near(-500*camera.scale+camera.x,40,"fit left");
        near((100+250)*camera.scale+camera.y,400,"fit center");
        camera.fit(Scene.bounds(Arrays.asList()),0,0,44); check(Double.isFinite(camera.scale),"empty fit finite");

        Scene.Image a=image("a.jpg",1000,1000), b=image("b.png",2000,1000), c=image("c.jpg",1000,2000);
        List<Scene.Image> all=new ArrayList<>(Arrays.asList(a,b,c)); Scene.layout(all,2,1);
        near(a.x,-1520,"center row"); near(b.x, -480,"spacing"); near(c.y,1040,"next row"); near(c.w,500,"aspect ratio");
        Scene.Box bounds=Scene.bounds(all); near(bounds.w(),3040,"workspace width"); near(bounds.h(),2040,"workspace height");
        Scene.layout(all,0,0); near(b.x,a.x+a.w,"zero gap"); near(c.y,1000,"auto columns");
        a.mtime=300; b.mtime=100; c.mtime=200;
        check(Scene.filterSort(all,"\\.JPG$","mtime").equals(Arrays.asList(c,a)),"regex and mtime");
        check(Scene.filterSort(all,"","name-reverse").equals(Arrays.asList(c,b,a)),"reverse names");
        check(Scene.filterSort(all,"","url").equals(Arrays.asList(a,b,c)),"path order");
        check(Scene.filterSort(all,"missing","name").isEmpty(),"no results");
        boolean invalid=false; try { Scene.filterSort(all,"[","name"); } catch(PatternSyntaxException e) { invalid=true; }
        check(invalid,"invalid regex surfaced");
        check(all.equals(Arrays.asList(a,b,c)),"sort leaves source list unchanged");

        check(Scene.maxLevel(128,256)==0,"small pyramid"); check(Scene.maxLevel(513,300)==2,"partial pyramid");
        Scene.Box pixels=new Scene.Box(0,0,513,300);
        check(Scene.tiles(513,300,0,pixels).size()==6,"edge tiles included");
        check(Scene.tiles(513,300,1,pixels).size()==2,"partial coarse tiles");
        check(Scene.tiles(513,300,2,pixels).equals(Arrays.asList(new Scene.Tile(2,0,0))),"coarsest tile");
        check(Scene.tiles(513,300,0,new Scene.Box(256,0,256,256)).equals(Arrays.asList(new Scene.Tile(0,1,0))),"exact viewport clipping");
        check(Scene.tiles(513,300,0,new Scene.Box(-500,-500,510,510)).equals(Arrays.asList(new Scene.Tile(0,0,0))),"negative viewport clipping");
        check(Scene.tiles(513,300,0,new Scene.Box(600,0,100,100)).isEmpty(),"offscreen empty");
        Scene.layout(Arrays.asList(a),1,1); camera.scale=a.width/a.w;
        check(Scene.level(a,camera)==0,"original size uses full resolution"); camera.scale/=4;
        check(Scene.level(a,camera)==2,"quarter size level"); camera.scale=1e-6;
        check(Scene.level(a,camera)==a.levelMax,"level capped to available tiles");
        Scene.Image large=image("cache",2305,1201); large.tilePixels=1024;
        Scene.Patch first=Scene.patch(large,0,0,0),second=Scene.patch(large,0,1,0),edge=Scene.patch(large,0,2,1);
        check(first.equals(new Scene.Patch(0,0,1025,1025,1)),"first block includes neighbor gutter");
        check(second.left()==1023&&second.right()==2049,"interior block has both gutters");
        check(first.right()-second.left()==2,"adjacent blocks share two filter pixels");
        check(edge.equals(new Scene.Patch(2047,1023,2305,1201,1)),"last block clips source edge");
        Scene.Patch sampled=Scene.patch(large,2,0,0);
        check(sampled.width()==577&&sampled.height()==301&&sampled.sample()==4,"sampled odd dimensions round up");
        check(Scene.tileKey(1,2,3)!=Scene.tileKey(2,2,3),"tile key distinguishes levels");
        check(Scene.tileKey(1,2,3)!=Scene.tileKey(1,3,2),"tile key distinguishes coordinates");
        List<Scene.Image> rowImages=new ArrayList<>();
        for(int j=0;j<1000;j++) rowImages.add(image("row"+j,100+j%513,100+j%127));
        Scene.layout(rowImages,100,1);
        Random random=new Random(731);
        for(int j=0;j<2000;j++) {
            int rowStart=random.nextInt(10)*100,rowEnd=rowStart+100;
            double left=(random.nextDouble()-.5)*300000;
            int expected=rowStart;
            while(expected<rowEnd&&rowImages.get(expected).x+rowImages.get(expected).w<=left) expected++;
            check(Scene.firstInRow(rowImages,rowStart,rowEnd,left)==expected,"binary viewport lookup matches full scan");
        }
        System.out.println("Passed "+checks+" geometry and workspace checks");
    }
}
