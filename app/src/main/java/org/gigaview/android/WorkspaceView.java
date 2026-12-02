package org.gigaview.android;

import android.content.Context;
import android.graphics.*;
import android.view.*;
import android.os.SystemClock;
import android.widget.OverScroller;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.PatternSyntaxException;

final class WorkspaceView extends View {
    final Scene.Camera camera=new Scene.Camera();
    final List<Scene.Image> images=new ArrayList<>();
    List<Scene.Image> visible=new ArrayList<>();
    final Set<String> selected=new HashSet<>(), removed=new HashSet<>();
    Set<String> isolated;
    String query="", sort="name", filterError="";
    int columns, background=Color.rgb(36,40,48);
    double spacing=1;
    boolean labels, multiSelect;
    boolean keyboardSelection;
    String focused;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    // Tile edges must not be independently antialiased: their shared edge is a hard clip.
    private final Paint tilePaint=new Paint(Paint.FILTER_BITMAP_FLAG);
    private final android.text.TextPaint labelPaint=new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rawVisible=new RectF(),nominal=new RectF(),screenClip=new RectF();
    private final Matrix imageToScreen=new Matrix(),bitmapToScreen=new Matrix();
    private final ArrayList<RenderImage> renderImages=new ArrayList<>();
    private static final class RenderImage {
        final Scene.Image image;
        final Matrix orientation,inverse=new Matrix();
        String label;
        int labelWidth=-1;
        RenderImage(Scene.Image image) { this.image=image; orientation=orientation(image); orientation.invert(inverse); }
    }
    private final OverScroller scroller;
    private int flingX,flingY;
    private boolean touching;
    private long settleAt;
    private final Runnable settled=()->{ settleAt=0; postInvalidateOnAnimation(); };
    private final TileCache cache;
    private final GestureDetector gestures;
    private final ScaleGestureDetector pinch;
    private final Runnable changed;
    private boolean fitOnResize=true, pinched;
    private float focusX,focusY;

    WorkspaceView(Context context,Library library,Runnable changed,Consumer<String> error) {
        super(context); this.changed=changed;
        long budget=Math.max(16L<<20, Math.min(128L<<20,Runtime.getRuntime().maxMemory()/4));
        scroller=new OverScroller(context);
        tilePaint.setAntiAlias(false);
        cache=new TileCache(library,budget,()->{ postInvalidateOnAnimation(); changed.run(); },error);
        setFocusable(true); setContentDescription("Image workspace. Drag to pan, pinch to zoom, tap to select, double tap for original size.");
        pinch=new ScaleGestureDetector(context,new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { pinched=true; focusX=d.getFocusX(); focusY=d.getFocusY(); return true; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                camera.zoom(d.getScaleFactor(),focusX,focusY);
                camera.x+=d.getFocusX()-focusX; camera.y+=d.getFocusY()-focusY;
                focusX=d.getFocusX(); focusY=d.getFocusY(); update(); return true;
            }
        });
        gestures=new GestureDetector(context,new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(android.view.MotionEvent e) { return true; }
            @Override public boolean onScroll(MotionEvent a,MotionEvent b,float dx,float dy) {
                if(!pinch.isInProgress()&&b.getPointerCount()==1) { camera.x-=dx; camera.y-=dy; update(); } return true;
            }
            @Override public boolean onFling(MotionEvent a,MotionEvent b,float vx,float vy) {
                if(pinched) return false;
                flingX=flingY=0;
                scroller.fling(0,0,(int)vx,(int)vy,-1000000000,1000000000,-1000000000,1000000000);
                postInvalidateOnAnimation(); return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if(!pinched) {
                    boolean ctrl=(KeyEvent.normalizeMetaState(e.getMetaState())&KeyEvent.META_CTRL_ON)!=0;
                    select(hit(e.getX(),e.getY()),multiSelect||ctrl);
                    performClick();
                }
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) { actual(hit(e.getX(),e.getY())); return true; }
            @Override public void onLongPress(MotionEvent e) { if(!pinched) select(hit(e.getX(),e.getY()),true); }
        });
    }
    void update() { postInvalidateOnAnimation(); changed.run(); }
    void relayout(boolean fit) {
        List<Scene.Image> candidates=new ArrayList<>();
        for(Scene.Image i:images) if(!removed.contains(i.id)&&(isolated==null||isolated.contains(i.id))) candidates.add(i);
        try { visible=Scene.filterSort(candidates,query,sort); filterError=""; }
        catch(PatternSyntaxException e) { visible=new ArrayList<>(); filterError=e.getDescription(); }
        Scene.layout(visible,columns,spacing);
        renderImages.clear();
        for(Scene.Image i:visible) renderImages.add(new RenderImage(i));
        boolean found=false; for(Scene.Image i:visible) if(i.id.equals(focused)) { found=true; break; }
        if(!found) focused=visible.isEmpty()?null:visible.get(0).id;
        if(fit) fit(false); else update();
    }
    void fit(boolean selection) {
        if(getWidth()==0||getHeight()==0) { fitOnResize=true; return; }
        List<Scene.Image> target=new ArrayList<>();
        if(selection) for(Scene.Image i:visible) if(selected.contains(i.id)) target.add(i);
        camera.fit(Scene.bounds(target.isEmpty()?visible:target),getWidth(),getHeight(),32*getResources().getDisplayMetrics().density); update();
    }
    void preserveCameraOnResize() { fitOnResize=false; }
    void actual(Scene.Image image) {
        if(image==null) { for(Scene.Image i:visible) if(selected.contains(i.id)) { image=i; break; } }
        if(image==null) for(Scene.Image i:visible) if(i.id.equals(focused)) { image=i; break; }
        if(image==null&&!visible.isEmpty()) image=visible.get(0);
        if(image==null) return;
        camera.scale=image.width/image.w;
        camera.x=getWidth()/2.0-(image.x+image.w/2)*camera.scale;
        camera.y=getHeight()/2.0-(image.y+image.h/2)*camera.scale; update();
    }
    void zoom(double factor) { camera.zoom(factor,getWidth()/2.0,getHeight()/2.0); update(); }
    private Scene.Image hit(float x,float y) {
        double wx=camera.worldX(x),wy=camera.worldY(y);
        for(int n=visible.size()-1;n>=0;n--) { Scene.Image i=visible.get(n); if(wx>=i.x&&wx<=i.x+i.w&&wy>=i.y&&wy<=i.y+i.h) return i; }
        return null;
    }
    private void select(Scene.Image i,boolean toggle) {
        boolean was=i!=null&&selected.contains(i.id);
        if(!toggle) for(Scene.Image v:visible) selected.remove(v.id);
        if(i!=null) { if(toggle&&was) selected.remove(i.id); else selected.add(i.id); }
        if(i!=null) focused=i.id;
        update();
    }
    void moveFocus(int dx,int dy) {
        Scene.Image current=null; for(Scene.Image i:visible) if(i.id.equals(focused)) current=i;
        if(current==null) { if(!visible.isEmpty()) focused=visible.get(0).id; update(); return; }
        Scene.Image best=null; double score=Double.POSITIVE_INFINITY;
        for(Scene.Image i:visible) {
            double x=i.x+i.w/2-(current.x+current.w/2),y=i.y+i.h/2-(current.y+current.h/2);
            double forward=x*dx+y*dy, side=Math.abs(x*dy-y*dx);
            if(forward>1e-6&&forward+side*3<score) { score=forward+side*3; best=i; }
        }
        if(best!=null) {
            focused=best.id;
            float left=(float)(best.x*camera.scale+camera.x),top=(float)(best.y*camera.scale+camera.y);
            float right=(float)((best.x+best.w)*camera.scale+camera.x),bottom=(float)((best.y+best.h)*camera.scale+camera.y);
            if(right<0||left>getWidth()||bottom<0||top>getHeight()) {
                camera.x=getWidth()/2.0-(best.x+best.w/2)*camera.scale; camera.y=getHeight()/2.0-(best.y+best.h/2)*camera.scale;
            }
        }
        update();
    }
    void toggleFocused() { for(Scene.Image i:visible) if(i.id.equals(focused)) { select(i,true); break; } }
    void cycleBackground() {
        int[] colors={0xff242830,Color.BLACK,0xff4b5262,Color.WHITE,0xff777777}; int j=0;
        for(int n=0;n<colors.length;n++) if(colors[n]==background) j=n;
        background=colors[(j+1)%colors.length]; update();
    }
    String status() {
        Scene.Image reference=null;
        for(Scene.Image i:visible) if(selected.contains(i.id)) { reference=i; break; }
        if(reference==null&&!visible.isEmpty()) reference=visible.get(0);
        double zoom=camera.scale*(reference==null?1:reference.w/reference.width)*100;
        return visible.size()+" / "+images.size()+" images · "+selected.size()+" selected · "+String.format(Locale.ROOT,"%.1f%%",zoom)+(keyboardSelection?" · Keyboard selection":"")+(cache.active()>0?" · Loading…":"");
    }
    @Override protected void onSizeChanged(int w,int h,int oldw,int oldh) {
        if(fitOnResize) { fitOnResize=false; fit(false); }
        else if(oldw>0&&oldh>0) { camera.x+=(w-oldw)/2.0; camera.y+=(h-oldh)/2.0; }
    }
    @Override protected void onDraw(Canvas canvas) {
        canvas.drawColor(background); cache.begin(background);
        boolean moving=touching||!scroller.isFinished()||SystemClock.uptimeMillis()<settleAt;
        double worldLeft=camera.worldX(0),worldRight=camera.worldX(getWidth());
        double worldTop=camera.worldY(0),worldBottom=camera.worldY(getHeight());
        int cols=Scene.layoutColumns(visible.size(),columns);
        int rows=(visible.size()+cols-1)/cols;
        double stride=1000+40*spacing;
        int firstRow=(int)Math.max(0,Math.min(rows,Math.floor((worldTop-1000)/stride)+1));
        int lastRow=(int)Math.max(0,Math.min(rows,Math.ceil(worldBottom/stride)));
        for(int row=firstRow;row<lastRow;row++) {
            int end=Math.min(visible.size(),(row+1)*cols);
            int first=Scene.firstInRow(visible,row*cols,end,worldLeft);
            for(int index=first;index<end;index++) {
                RenderImage state=renderImages.get(index); Scene.Image i=state.image;
                if(i.x>=worldRight) break;
                float left=(float)(i.x*camera.scale+camera.x),top=(float)(i.y*camera.scale+camera.y);
                float w=(float)(i.w*camera.scale),h=(float)(i.h*camera.scale);
                float ratio=(float)(i.w/i.width*camera.scale);
                if(ratio<=0||!Float.isFinite(ratio)) continue;
                rawVisible.set(Math.max(0,-left/ratio),Math.max(0,-top/ratio),Math.min(i.width,(getWidth()-left)/ratio),Math.min(i.height,(getHeight()-top)/ratio));
                state.inverse.mapRect(rawVisible);
                imageToScreen.set(state.orientation); imageToScreen.postScale(ratio,ratio); imageToScreen.postTranslate(left,top);
                int level=Scene.level(i,camera);
                // Request a stable overview first, then interactive coarse detail. Existing fine
                // blocks remain usable during motion; new fine work waits until gestures settle.
                requestLevel(i,i.levelMax,-1e12);
                if(moving&&level<i.levelMax) requestLevel(i,level+1,-1e9);
                drawLevel(canvas,i,level,!moving);
                if(selected.contains(i.id)) {
                    paint.setColor(0x2289e1b0); canvas.drawRect(left,top,left+w,top+h,paint);
                    paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(3*getResources().getDisplayMetrics().density); paint.setColor(0xff89e1b0);
                    canvas.drawRect(left,top,left+w,top+h,paint); paint.setStyle(Paint.Style.FILL);
                }
                if(keyboardSelection&&i.id.equals(focused)) {
                    paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(2*getResources().getDisplayMetrics().density); paint.setColor(0xffffd66b);
                    canvas.drawRect(left-4,top-4,left+w+4,top+h+4,paint); paint.setStyle(Paint.Style.FILL);
                }
                if(labels) {
                    labelPaint.setTextSize(13*getResources().getDisplayMetrics().scaledDensity);
                    int width=Math.max(1,(int)w);
                    if(state.label==null||Math.abs(width-state.labelWidth)>=16) {
                        state.label=android.text.TextUtils.ellipsize(i.name,labelPaint,width,android.text.TextUtils.TruncateAt.END).toString(); state.labelWidth=width;
                    }
                    float textY=Math.max(labelPaint.getTextSize()+4,top-6);
                    paint.setColor(0xcc171a20); canvas.drawRect(left,textY-labelPaint.getTextSize()-3,left+labelPaint.measureText(state.label)+8,textY+4,paint);
                    labelPaint.setColor(Color.WHITE); canvas.drawText(state.label,left+4,textY,labelPaint);
                }
            }
        }
        cache.end();
        if(visible.isEmpty()) {
            paint.setColor(0xffb8c2ce); paint.setTextAlign(Paint.Align.CENTER); paint.setTextSize(17*getResources().getDisplayMetrics().scaledDensity);
            String text=images.isEmpty()?"Open images, a folder, or a GigaView cache":filterError.isEmpty()?"No matching images":"Invalid regex: "+filterError;
            canvas.drawText(text,getWidth()/2f,getHeight()/2f,paint); paint.setTextAlign(Paint.Align.LEFT);
        }
    }
    private void requestLevel(Scene.Image i,int level,double priority) {
        double step=i.tilePixels*Math.pow(2,level);
        int x0=Math.max(0,(int)Math.floor(rawVisible.left/step)),y0=Math.max(0,(int)Math.floor(rawVisible.top/step));
        int x1=(int)Math.min(Math.ceil(i.rawWidth/step),Math.ceil(rawVisible.right/step));
        int y1=(int)Math.min(Math.ceil(i.rawHeight/step),Math.ceil(rawVisible.bottom/step));
        for(int y=y0;y<y1;y++) for(int x=x0;x<x1;x++) cache.get(i,level,x,y,priority+distance(x,y,step),true);
    }
    private double distance(int x,int y,double step) {
        double dx=(x+.5)*step-rawVisible.centerX(),dy=(y+.5)*step-rawVisible.centerY();
        return (dx*dx+dy*dy)/(step*step);
    }
    private void drawLevel(Canvas canvas,Scene.Image i,int level,boolean request) {
        double step=i.tilePixels*Math.pow(2,level);
        int x0=Math.max(0,(int)Math.floor(rawVisible.left/step)),y0=Math.max(0,(int)Math.floor(rawVisible.top/step));
        int x1=(int)Math.min(Math.ceil(i.rawWidth/step),Math.ceil(rawVisible.right/step));
        int y1=(int)Math.min(Math.ceil(i.rawHeight/step),Math.ceil(rawVisible.bottom/step));
        for(int y=y0;y<y1;y++) for(int x=x0;x<x1;x++) {
            TileBitmap tile=cache.get(i,level,x,y,distance(x,y,step),request);
            TileBitmap behind=tile!=null&&tile.coverage!=null?cache.ancestor(i,level,x,y):null;
            if(tile==null) tile=cache.ancestor(i,level,x,y);
            if(tile==null) continue;
            nominal.set((float)(x*step),(float)(y*step),(float)Math.min(i.rawWidth,(x+1)*step),(float)Math.min(i.rawHeight,(y+1)*step));
            if(behind!=null) drawBlock(canvas,behind,imageToScreen,nominal,screenClip,bitmapToScreen,tilePaint);
            drawBlock(canvas,tile,imageToScreen,nominal,screenClip,bitmapToScreen,tilePaint);
        }
    }
    static void drawBlock(Canvas canvas,TileBitmap tile,Matrix imageToScreen,RectF nominal,RectF screenClip,Matrix bitmapToScreen,Paint tilePaint) {
        Scene.Patch patch=tile.patch;
        bitmapToScreen.setScale(patch.sample(),patch.sample());
        bitmapToScreen.postTranslate((float)((double)patch.left()*patch.sample()),(float)((double)patch.top()*patch.sample()));
        bitmapToScreen.postConcat(imageToScreen);
        if(tile.coverage==null) {
            screenClip.set(nominal);
            drawClippedBlock(canvas,tile,imageToScreen,screenClip,bitmapToScreen,tilePaint);
        } else for(Scene.Box area:tile.coverage) {
            screenClip.set(Math.max(nominal.left,(float)(area.x()*patch.sample())),Math.max(nominal.top,(float)(area.y()*patch.sample())),
                Math.min(nominal.right,(float)((area.x()+area.w())*patch.sample())),Math.min(nominal.bottom,(float)((area.y()+area.h())*patch.sample())));
            if(screenClip.width()>0&&screenClip.height()>0) drawClippedBlock(canvas,tile,imageToScreen,screenClip,bitmapToScreen,tilePaint);
        }
    }
    private static void drawClippedBlock(Canvas canvas,TileBitmap tile,Matrix imageToScreen,RectF screenClip,Matrix bitmapToScreen,Paint tilePaint) {
            imageToScreen.mapRect(screenClip);
            // Every shared edge uses exactly the same screen coordinate. Hard integer
            // clips plus a real neighboring-pixel gutter prevent dark filtering seams.
            int l=Math.round(screenClip.left),t=Math.round(screenClip.top),r=Math.round(screenClip.right),b=Math.round(screenClip.bottom);
            if(l>=r||t>=b) return;
            canvas.save(); canvas.clipRect(l,t,r,b);
            canvas.drawBitmap(tile.bitmap,bitmapToScreen,tilePaint); canvas.restore();
    }
    @Override public void computeScroll() {
        if(scroller.computeScrollOffset()) {
            int x=scroller.getCurrX(),y=scroller.getCurrY();
            camera.x+=x-flingX; camera.y+=y-flingY; flingX=x; flingY=y;
            update();
            if(scroller.isFinished()) settle();
        }
    }
    private void settle() {
        removeCallbacks(settled); settleAt=SystemClock.uptimeMillis()+80; postDelayed(settled,80);
    }
    static Matrix orientation(Scene.Image i) {
        float w=i.rawWidth,h=i.rawHeight;
        float[] values=switch(i.orientation) {
            case 2 -> new float[]{-1,0,w,0,1,0,0,0,1};
            case 3 -> new float[]{-1,0,w,0,-1,h,0,0,1};
            case 4 -> new float[]{1,0,0,0,-1,h,0,0,1};
            case 5 -> new float[]{0,1,0,1,0,0,0,0,1};
            case 6 -> new float[]{0,-1,h,1,0,0,0,0,1};
            case 7 -> new float[]{0,-1,h,-1,0,w,0,0,1};
            case 8 -> new float[]{0,1,0,-1,0,w,0,0,1};
            default -> new float[]{1,0,0,0,1,0,0,0,1};
        };
        Matrix m=new Matrix(); m.setValues(values); return m;
    }
    @Override public boolean onTouchEvent(MotionEvent e) {
        if(e.getActionMasked()==MotionEvent.ACTION_DOWN) {
            touching=true; pinched=false; scroller.forceFinished(true); removeCallbacks(settled);
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        pinch.onTouchEvent(e); gestures.onTouchEvent(e);
        if(e.getActionMasked()==MotionEvent.ACTION_UP||e.getActionMasked()==MotionEvent.ACTION_CANCEL) { touching=false; settle(); }
        return true;
    }
    @Override public boolean performClick() { super.performClick(); return true; }
    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if(e.getAction()==MotionEvent.ACTION_SCROLL) { camera.zoom(Math.pow(1.15,e.getAxisValue(MotionEvent.AXIS_VSCROLL)),e.getX(),e.getY()); settle(); update(); return true; }
        return super.onGenericMotionEvent(e);
    }
    void clearCache() { cache.clear(); }
    void close() { removeCallbacks(settled); scroller.forceFinished(true); cache.close(); }
}
