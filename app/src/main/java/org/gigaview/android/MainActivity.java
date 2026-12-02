package org.gigaview.android;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;

/** Native Android UI; no WebView, external storage permission, or runtime dependencies. */
public final class MainActivity extends Activity {
    private static final int FILES=10,FOLDER=11,DATABASE=12;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final List<JSONObject> sources=new ArrayList<>();
    private Library library;
    private WorkspaceView workspace;
    private TextView status;
    private EditText search;
    private LinearLayout chrome,root;
    private volatile boolean destroyed;
    private boolean busy,fullscreen,resumed;
    private int watchSeconds;
    private String progress="";
    private JSONObject restore;
    private long lastChange;
    private boolean statusPending,savePending;
    private final Runnable saveLater=new Runnable() {
        @Override public void run() {
            long wait=700-(SystemClock.uptimeMillis()-lastChange);
            if(wait>0) main.postDelayed(this,wait);
            else { savePending=false; save(); }
        }
    };
    private final Runnable statusLater=()->{
        statusPending=false;
        if(status==null||workspace==null||destroyed) return;
        String text=busy?progress:workspace.status()+(workspace.multiSelect?" · Multi-select":"")+(workspace.isolated!=null?" · Selection workspace":"");
        if(!text.contentEquals(status.getText())) status.setText(text);
    };
    private final Runnable watchTick=()->pollServers();

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        library=new Library(getContentResolver(),getFilesDir());
        root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(0xff171a20);
        // Android 15 enforces edge-to-edge. Keep every control clear of bars and cutouts.
        root.setOnApplyWindowInsetsListener((v,insets)->{
            if(Build.VERSION.SDK_INT>=30) {
                android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            } else v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        chrome=new LinearLayout(this); chrome.setOrientation(LinearLayout.VERTICAL); root.addView(chrome);
        LinearLayout row=row(); chrome.addView(scroll(row));
        TextView title=new TextView(this); title.setText("▦  GigaView"); title.setTextColor(0xff89e1b0); title.setTextSize(21); title.setPadding(dp(12),0,dp(16),0); row.addView(title);
        button(row,"Open images",()->pick(FILES)); button(row,"Folder",()->pick(FOLDER)); button(row,"Cache",()->pick(DATABASE)); button(row,"Server",this::serverDialog);
        LinearLayout tools=row(); chrome.addView(scroll(tools));
        button(tools,"Fit",()->workspace.fit(true)); button(tools,"1:1",()->workspace.actual(null));
        button(tools,"−",()->workspace.zoom(.8)); button(tools,"+",()->workspace.zoom(1.25));
        button(tools,"Select",()->{ workspace.multiSelect=!workspace.multiSelect; workspace.update(); toast(workspace.multiSelect?"Multi-select on: tap images to toggle":"Multi-select off"); });
        button(tools,"Arrange",this::arrangeDialog); button(tools,"More",this::more);
        search=new EditText(this); search.setSingleLine(true); search.setTextSize(14); search.setHint("Search filenames · regular expression"); search.setContentDescription("Search filenames using a regular expression"); search.setPadding(dp(12),0,dp(12),0);
        chrome.addView(search,new LinearLayout.LayoutParams(-1,dp(48)));
        workspace=new WorkspaceView(this,library,this::changed,this::toast);
        root.addView(workspace,new LinearLayout.LayoutParams(-1,0,1));
        status=new TextView(this); status.setTextSize(12); status.setTextColor(0xffb8c2ce); status.setPadding(dp(12),dp(8),dp(12),dp(8)); status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setSingleLine(true); status.setEllipsize(TextUtils.TruncateAt.END);
        root.addView(status,new LinearLayout.LayoutParams(-1,dp(36))); setContentView(root);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) { }
            public void onTextChanged(CharSequence s,int start,int before,int count) {
                workspace.query=s.toString(); workspace.relayout(true);
                search.setError(workspace.filterError.isEmpty()?null:workspace.filterError);
            }
            public void afterTextChanged(Editable e) { }
        });
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        search.setOnEditorActionListener((v,action,event)->{
            if(action==android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                workspace.requestFocus(); ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(search.getWindowToken(),0); return true;
            } return false;
        });
        workspace.setFocusableInTouchMode(true); workspace.requestFocus();
        try {
            String json=getPreferences(0).getString(stateKey(),"");
            if(!json.isEmpty()) { restore=new JSONObject(json); restoreSettings(restore); }
        } catch(JSONException e) { toast("Saved workspace could not be restored"); }
        List<JSONObject> initial=new ArrayList<>(sources);
        if(!initial.isEmpty()) load(initial,false,false,true);
        receive(getIntent()); changed();
    }
    private int dp(int value) { return Math.round(value*getResources().getDisplayMetrics().density); }
    private LinearLayout row() { LinearLayout r=new LinearLayout(this); r.setGravity(Gravity.CENTER_VERTICAL); return r; }
    private HorizontalScrollView scroll(LinearLayout row) {
        HorizontalScrollView s=new HorizontalScrollView(this); s.setHorizontalScrollBarEnabled(false); s.addView(row); return s;
    }
    private void button(LinearLayout row,String title,Runnable action) {
        Button b=new Button(this); b.setText(title); b.setTextSize(13); b.setAllCaps(false); b.setMinWidth(dp(48)); b.setMinimumWidth(dp(48)); b.setContentDescription(title);
        row.addView(b,new LinearLayout.LayoutParams(-2,dp(48))); b.setOnClickListener(v->action.run());
    }
    private void toast(String message) { if(!destroyed) Toast.makeText(this,message,Toast.LENGTH_LONG).show(); }
    private void changed() {
        if(status==null||workspace==null||destroyed) return;
        // Never format status strings, request TextView layout, or rebuild a save callback
        // for every gesture event / bitmap completion. Rendering has its own frame clock.
        if(!statusPending) { statusPending=true; main.postDelayed(statusLater,120); }
        lastChange=SystemClock.uptimeMillis();
        if(!savePending) { savePending=true; main.postDelayed(saveLater,700); }
    }
    private boolean available() { if(busy) { toast("Please wait for the current import to finish"); return false; } return true; }
    private void pick(int request) {
        if(!available()) return;
        Intent intent=new Intent(request==FOLDER?Intent.ACTION_OPEN_DOCUMENT_TREE:Intent.ACTION_OPEN_DOCUMENT);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if(request!=FOLDER) { intent.addCategory(Intent.CATEGORY_OPENABLE); intent.setType(request==DATABASE?"*/*":"image/*"); intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,request==FILES); }
        startActivityForResult(intent,request);
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(result!=RESULT_OK||data==null) return;
        List<JSONObject> specs=new ArrayList<>();
        List<Uri> uris=new ArrayList<>();
        if(data.getClipData()!=null) for(int j=0;j<data.getClipData().getItemCount();j++) uris.add(data.getClipData().getItemAt(j).getUri());
        else if(data.getData()!=null) uris.add(data.getData());
        for(Uri uri:uris) {
            try { getContentResolver().takePersistableUriPermission(uri,data.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch(SecurityException e) { toast("This provider grants temporary access; reopen these images after restarting"); }
            specs.add(spec(request==FOLDER?"folder":request==DATABASE?"database":"file",uri.toString()));
        }
        if(!specs.isEmpty()) load(specs,false,true,false);
    }
    private static JSONObject spec(String kind,String uri) {
        JSONObject o=new JSONObject(); try { o.put("kind",kind); o.put("uri",uri); } catch(JSONException e) { throw new IllegalStateException(e); } return o;
    }
    private void receive(Intent intent) {
        if(intent==null) return;
        ArrayList<Uri> uris=new ArrayList<>(); String action=intent.getAction();
        if(Intent.ACTION_SEND.equals(action)) { Uri uri=intent.getParcelableExtra(Intent.EXTRA_STREAM); if(uri!=null) uris.add(uri); }
        else if(Intent.ACTION_SEND_MULTIPLE.equals(action)) { ArrayList<Uri> extra=intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM); if(extra!=null) uris.addAll(extra); }
        else if(Intent.ACTION_VIEW.equals(action)&&intent.getData()!=null) uris.add(intent.getData());
        if(uris.isEmpty()) return;
        List<JSONObject> specs=new ArrayList<>(); for(Uri uri:uris) if("content".equals(uri.getScheme())) specs.add(spec("file",uri.toString()));
        if(specs.isEmpty()) return;
        // Initial restoration and a share intent may arrive together; serialize the imports.
        if(busy) { main.postDelayed(()->{ if(!destroyed) receive(intent); },250); return; }
        load(specs,false,true,false);
    }
    private void load(List<JSONObject> specs,boolean refresh,boolean add,boolean restoring) {
        if(destroyed||busy) return;
        for(JSONObject source:specs) {
            boolean exists=false;
            for(JSONObject old:sources) if(old.optString("kind").equals(source.optString("kind"))&&old.optString("uri").equals(source.optString("uri"))) { exists=true; break; }
            if(!exists) sources.add(source);
        }
        busy=true; progress=refresh?"Refreshing sources…":"Reading images…"; changed(); workspace.clearCache();
        boolean hadImages=!workspace.images.isEmpty();
        io.execute(()->{
            List<Scene.Image> loaded=new ArrayList<>(); List<JSONObject> successful=new ArrayList<>(); List<String> errors=new ArrayList<>();
            JSONObject options=null; int skipped=0;
            if(refresh) library.reset();
            for(JSONObject source:specs) {
                if(destroyed) break;
                try { Library.Result result=library.open(source,refresh); loaded.addAll(result.images()); skipped+=result.skipped(); successful.add(source); if(result.options()!=null) options=result.options(); }
                catch(Exception|OutOfMemoryError e) { errors.add(source.optString("kind")+": "+e.getMessage()); }
            }
            JSONObject defaults=options; int failures=skipped;
            main.post(()->{
                if(destroyed) return;
                busy=false;
                // Failed refresh sources keep their source specification so Refresh can retry.
                if(!add) workspace.images.clear();
                Map<String,Scene.Image> unique=new LinkedHashMap<>();
                for(Scene.Image i:workspace.images) unique.put(i.id,i);
                for(Scene.Image i:loaded) unique.put(i.id,i);
                workspace.images.clear(); workspace.images.addAll(unique.values());
                for(JSONObject source:successful) {
                    boolean exists=false; for(JSONObject old:sources) if(old.optString("kind").equals(source.optString("kind"))&&old.optString("uri").equals(source.optString("uri"))) { exists=true; break; }
                    if(!exists) sources.add(source);
                }
                if(!hadImages&&!restoring&&defaults!=null) serverDefaults(defaults);
                workspace.clearCache();
                workspace.relayout(!refresh&&!restoring);
                if(restoring&&restore!=null) {
                    if(restore.optBoolean("fitOnOpen")) workspace.fit(false);
                    else {
                        workspace.camera.scale=restore.optDouble("scale",workspace.camera.scale); workspace.camera.x=restore.optDouble("x",workspace.camera.x); workspace.camera.y=restore.optDouble("y",workspace.camera.y);
                        workspace.preserveCameraOnResize();
                    }
                    restore=null;
                }
                if(failures>0) toast("Skipped "+failures+" unsupported or unreadable images");
                if(!errors.isEmpty()) new AlertDialog.Builder(this).setTitle("Some sources could not be opened").setMessage(String.join("\n\n",errors)).setPositiveButton("OK",null).show();
                workspace.update(); save(); scheduleWatch();
            });
        });
    }
    private void serverDefaults(JSONObject o) {
        workspace.columns=Math.max(0,Math.min(1000,o.optInt("columns")));
        workspace.spacing=Math.max(0,Math.min(20,o.optDouble("spacing",1)));
        workspace.sort=o.optString("sort","name"); workspace.labels=o.optBoolean("labels");
        watchSeconds=Math.max(0,Math.min(3600,(int)Math.ceil(o.optDouble("watch",0))));
        try { workspace.background=Color.parseColor(o.optString("background","#242830")); } catch(IllegalArgumentException ignored) { }
    }
    private void serverDialog() {
        if(!available()) return;
        EditText url=new EditText(this); url.setSingleLine(true); url.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_URI);
        url.setHint("http://192.168.1.10:8080"); url.setText(getPreferences(0).getString("server","http://192.168.1.10:8080"));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Connect to GigaView WebGL").setMessage("Enter the WebGL server address reachable from this device. Use 10.0.2.2 for your computer from an Android emulator.").setView(url).setNegativeButton("Cancel",null).setPositiveButton("Connect",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try { String base=Library.serverUrl(url.getText().toString()); getPreferences(0).edit().putString("server",base).apply(); dialog.dismiss(); load(Collections.singletonList(spec("server",base)),false,true,false); }
            catch(Exception e) { url.setError(e.getMessage()); }
        })); dialog.show();
    }
    private void arrangeDialog() {
        LinearLayout panel=new LinearLayout(this); panel.setOrientation(LinearLayout.VERTICAL); panel.setPadding(dp(20),dp(8),dp(20),dp(8));
        String[] names={"Name","Name, reverse","Modified","Modified, reverse","Path","Path, reverse"};
        String[] values={"name","name-reverse","mtime","mtime-reverse","url","url-reverse"};
        Spinner sort=new Spinner(this); sort.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,names));
        for(int j=0;j<values.length;j++) if(values[j].equals(workspace.sort)) sort.setSelection(j);
        panel.addView(sort);
        EditText columns=new EditText(this); columns.setInputType(2); columns.setHint("Columns (0 = automatic)"); columns.setText(""+workspace.columns);
        TextView columnLabel=new TextView(this); columnLabel.setText("Columns (0 = automatic)"); panel.addView(columnLabel); panel.addView(columns);
        EditText spacing=new EditText(this); spacing.setInputType(8194); spacing.setText(""+workspace.spacing);
        TextView spacingLabel=new TextView(this); spacingLabel.setText("Spacing (0–20)"); panel.addView(spacingLabel); panel.addView(spacing);
        CheckBox labels=new CheckBox(this); labels.setText("Show filenames"); labels.setChecked(workspace.labels); panel.addView(labels);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Arrange workspace").setView(panel).setNegativeButton("Cancel",null).setPositiveButton("Apply",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try {
                int count=Integer.parseInt(columns.getText().toString()); double gap=Double.parseDouble(spacing.getText().toString());
                if(count<0||count>1000) { columns.setError("Use 0–1000"); return; }
                if(!Double.isFinite(gap)||gap<0||gap>20) { spacing.setError("Use 0–20"); return; }
                workspace.columns=count; workspace.spacing=gap; workspace.labels=labels.isChecked(); workspace.sort=values[sort.getSelectedItemPosition()]; workspace.relayout(true); dialog.dismiss();
            } catch(NumberFormatException e) { toast("Enter valid columns and spacing"); }
        })); dialog.show();
    }
    private void more() {
        String[] actions={"Background","Refresh sources","Explore selection","Show full workspace","Remove selected from workspace","Clear selection and search","Clear tile cache","Fullscreen","Controls","Reset workspace","Live server refresh","Duplicate workspace","Selection in new viewer"};
        new AlertDialog.Builder(this).setTitle("Workspace").setItems(actions,(d,n)->{
            switch(n) {
                case 0 -> workspace.cycleBackground();
                case 1 -> { if(available()) load(new ArrayList<>(sources),true,false,false); }
                case 2 -> { if(workspace.selected.isEmpty()) toast("Select images first"); else { workspace.isolated=new HashSet<>(workspace.selected); workspace.relayout(true); } }
                case 3 -> { workspace.isolated=null; workspace.relayout(true); }
                case 4 -> { workspace.removed.addAll(workspace.selected); workspace.selected.clear(); workspace.relayout(true); }
                case 5 -> { workspace.selected.clear(); search.setText(""); workspace.update(); }
                case 6 -> workspace.clearCache();
                case 7 -> toggleFullscreen();
                case 8 -> help();
                case 9 -> { if(available()) new AlertDialog.Builder(this).setTitle("Reset workspace?").setMessage("Clear the saved workspace and imported cache snapshots. Your original files are kept.").setNegativeButton("Cancel",null).setPositiveButton("Reset",(a,b)->reset()).show(); }
                case 10 -> watchDialog();
                case 11 -> newViewer(false);
                case 12 -> newViewer(true);
            }
        }).show();
    }
    private void toggleFullscreen() {
        fullscreen=!fullscreen; chrome.setVisibility(fullscreen?View.GONE:View.VISIBLE);
        if(Build.VERSION.SDK_INT>=30) {
            WindowInsetsController c=getWindow().getInsetsController();
            if(c!=null) { c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE); if(fullscreen) c.hide(WindowInsets.Type.systemBars()); else c.show(WindowInsets.Type.systemBars()); }
        } else getWindow().getDecorView().setSystemUiVisibility(fullscreen?5894:0);
        status.setOnClickListener(v->{ if(fullscreen) toggleFullscreen(); });
    }
    private String stateKey() { String key=getIntent().getStringExtra("workspaceKey"); return key==null?"workspace":"workspace-"+key; }
    private void newViewer(boolean selection) {
        if(!available()) return;
        if(selection&&workspace.selected.isEmpty()) { toast("Select images first"); return; }
        try {
            JSONObject state=snapshot();
            if(selection) state.put("isolated",new JSONArray(workspace.selected));
            state.put("fitOnOpen",true);
            String key=UUID.randomUUID().toString();
            getPreferences(0).edit().putString("workspace-"+key,state.toString()).apply();
            // A new task has its own persistent state and can be revisited from Android Recents.
            startActivity(new Intent(this,MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT|Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                .putExtra("workspaceKey",key));
        } catch(JSONException e) { toast("Could not duplicate workspace"); }
    }
    private void help() {
        new AlertDialog.Builder(this).setTitle("Explore the big picture").setMessage("Drag to pan · Pinch to zoom\nTap to select · Long press to toggle selection\nSelect enables multiple image selection\nDouble tap or 1:1 shows original pixel size\nFit frames selection, or all visible images\n\nSearch accepts case-insensitive regular expressions. Arrange changes sorting, columns, spacing and filenames. More offers backgrounds, refresh, selection exploration and new viewers in Android Recents.\n\nKeyboard: arrows / IJKL pan, W/S zoom, X fit, N original size, B background, / search, Delete remove, Escape clear or exit fullscreen. Ctrl E toggles keyboard selection; arrows focus, Enter selects, Shift + arrows pans. O opens selection in a new viewer, Shift D duplicates. 1/2/3 sort (Shift reverses), F5 refreshes, C clears tiles, H opens help. Mouse wheel zooms.\n\nRemoval only changes this workspace. Local images stay on your device. SQLite caches are copied to private storage and opened read-only. Tap the status bar to exit fullscreen.").setPositiveButton("Done",null).show();
    }
    private void reset() {
        watchSeconds=0; scheduleWatch();
        sources.clear(); workspace.clearCache(); workspace.images.clear(); workspace.selected.clear(); workspace.removed.clear(); workspace.isolated=null; search.setText(""); workspace.relayout(true); save();
        Set<String> retained=new HashSet<>();
        for(Object value:getPreferences(0).getAll().values()) if(value instanceof String) {
            try {
                JSONArray entries=new JSONObject((String)value).optJSONArray("sources");
                if(entries!=null) for(int j=0;j<entries.length();j++) retained.add(entries.getJSONObject(j).optString("snapshot"));
            } catch(JSONException ignored) { }
        }
        io.execute(()->{
            library.reset(); java.io.File[] files=getFilesDir().listFiles();
            if(files!=null) for(java.io.File f:files) if((f.getName().endsWith(".sqlite3")||f.getName().endsWith(".sqlite3.tmp"))&&!retained.contains(f.getName())) f.delete();
        });
    }
    private void watchDialog() {
        EditText seconds=new EditText(this); seconds.setInputType(2); seconds.setText(""+watchSeconds);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Live server refresh").setMessage("Seconds between server rescans (0 = off, maximum 3600). Runs while the viewer is visible and preserves the camera and selection. Local files and copied caches use manual Refresh.").setView(seconds).setNegativeButton("Cancel",null).setPositiveButton("Apply",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try { int value=Integer.parseInt(seconds.getText().toString()); if(value<0||value>3600) throw new NumberFormatException(); watchSeconds=value; scheduleWatch(); save(); dialog.dismiss(); }
            catch(NumberFormatException e) { seconds.setError("Use 0–3600"); }
        })); dialog.show();
    }
    private void scheduleWatch() {
        main.removeCallbacks(watchTick);
        if(resumed&&!destroyed&&watchSeconds>0) main.postDelayed(watchTick,watchSeconds*1000L);
    }
    private void pollServers() {
        if(!resumed||destroyed||watchSeconds==0) return;
        if(busy) { scheduleWatch(); return; }
        List<JSONObject> servers=new ArrayList<>();
        for(JSONObject spec:sources) if("server".equals(spec.optString("kind"))) servers.add(spec);
        if(servers.isEmpty()) { scheduleWatch(); return; }
        busy=true; progress="Checking server images…"; changed();
        io.execute(()->{
            Map<String,List<Scene.Image>> results=new LinkedHashMap<>();
            for(JSONObject spec:servers) {
                if(destroyed) break;
                try { results.put("http:"+spec.getString("uri")+":",library.open(spec,true).images()); }
                catch(Exception|OutOfMemoryError ignored) { /* Keep last working images; manual refresh reports errors. */ }
            }
            main.post(()->{
                if(destroyed) return;
                busy=false;
                boolean modified=false;
                for(Map.Entry<String,List<Scene.Image>> entry:results.entrySet()) {
                    Map<String,String> before=new HashMap<>(), after=new HashMap<>();
                    for(Scene.Image i:workspace.images) if(i.id.startsWith(entry.getKey())) before.put(i.id,i.revision);
                    for(Scene.Image i:entry.getValue()) after.put(i.id,i.revision);
                    if(!before.equals(after)) {
                        workspace.images.removeIf(i->i.id.startsWith(entry.getKey())); workspace.images.addAll(entry.getValue()); modified=true;
                    }
                }
                if(modified) { workspace.clearCache(); workspace.relayout(false); }
                changed(); scheduleWatch();
            });
        });
    }
    private JSONObject snapshot() throws JSONException {
        JSONObject o=new JSONObject(); o.put("sources",new JSONArray(sources)); o.put("selected",new JSONArray(workspace.selected)); o.put("removed",new JSONArray(workspace.removed));
        if(workspace.isolated!=null) o.put("isolated",new JSONArray(workspace.isolated));
        o.put("query",workspace.query); o.put("sort",workspace.sort); o.put("columns",workspace.columns); o.put("spacing",workspace.spacing); o.put("labels",workspace.labels); o.put("background",workspace.background); o.put("multi",workspace.multiSelect);
        o.put("watch",watchSeconds); o.put("scale",workspace.camera.scale); o.put("x",workspace.camera.x); o.put("y",workspace.camera.y); return o;
    }
    private void restoreSettings(JSONObject o) throws JSONException {
        JSONArray specs=o.optJSONArray("sources"); if(specs!=null) for(int j=0;j<specs.length();j++) sources.add(specs.getJSONObject(j));
        readSet(o.optJSONArray("selected"),workspace.selected); readSet(o.optJSONArray("removed"),workspace.removed);
        if(o.has("isolated")) { workspace.isolated=new HashSet<>(); readSet(o.getJSONArray("isolated"),workspace.isolated); }
        workspace.sort=o.optString("sort","name"); workspace.columns=o.optInt("columns"); workspace.spacing=o.optDouble("spacing",1); workspace.labels=o.optBoolean("labels"); workspace.background=o.optInt("background",0xff242830); workspace.multiSelect=o.optBoolean("multi"); watchSeconds=o.optInt("watch",0);
        search.setText(o.optString("query"));
    }
    private void readSet(JSONArray array,Set<String> set) throws JSONException { if(array!=null) for(int j=0;j<array.length();j++) set.add(array.getString(j)); }
    private void save() { if(workspace==null||busy) return; try { getPreferences(0).edit().putString(stateKey(),snapshot().toString()).apply(); } catch(JSONException ignored) { } }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        try { getPreferences(0).edit().putString(stateKey(),busy&&restore!=null?restore.toString():snapshot().toString()).apply(); } catch(JSONException ignored) { }
    }
    @Override protected void onResume() { super.onResume(); resumed=true; scheduleWatch(); }
    @Override protected void onPause() { resumed=false; main.removeCallbacks(watchTick); save(); super.onPause(); }
    @Override protected void onDestroy() {
        destroyed=true; main.removeCallbacksAndMessages(null); workspace.close(); io.execute(library::close); io.shutdown(); super.onDestroy();
    }
    @Override public void onTrimMemory(int level) { super.onTrimMemory(level); if(workspace!=null&&level>=TRIM_MEMORY_RUNNING_LOW) workspace.clearCache(); }
    @Override public void onBackPressed() {
        if(fullscreen) toggleFullscreen();
        else if(!workspace.query.isEmpty()||!workspace.selected.isEmpty()) { search.setText(""); workspace.selected.clear(); workspace.update(); }
        else if(workspace.isolated!=null) { workspace.isolated=null; workspace.relayout(true); }
        else super.onBackPressed();
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if(event.getAction()!=KeyEvent.ACTION_DOWN || search.hasFocus()) return super.dispatchKeyEvent(event);
        int key=event.getKeyCode();
        if(key==KeyEvent.KEYCODE_E&&event.isCtrlPressed()) { workspace.keyboardSelection=!workspace.keyboardSelection; workspace.update(); return true; }
        if(key==KeyEvent.KEYCODE_O) { newViewer(true); return true; }
        if(key==KeyEvent.KEYCODE_D&&event.isShiftPressed()) { newViewer(false); return true; }
        if(workspace.keyboardSelection&&!event.isShiftPressed()) {
            switch(key) {
                case KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_J -> { workspace.moveFocus(-1,0); return true; }
                case KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_L -> { workspace.moveFocus(1,0); return true; }
                case KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_I -> { workspace.moveFocus(0,-1); return true; }
                case KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_K -> { workspace.moveFocus(0,1); return true; }
                case KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_DPAD_CENTER -> { workspace.toggleFocused(); return true; }
            }
        }
        double step=event.isCtrlPressed()?160:45;
        switch(event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_J -> workspace.camera.x+=step;
            case KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_L -> workspace.camera.x-=step;
            case KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_I -> workspace.camera.y+=step;
            case KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_K -> workspace.camera.y-=step;
            case KeyEvent.KEYCODE_W -> workspace.zoom(1.25);
            case KeyEvent.KEYCODE_S -> workspace.zoom(.8);
            case KeyEvent.KEYCODE_X -> workspace.fit(true);
            case KeyEvent.KEYCODE_N -> workspace.actual(null);
            case KeyEvent.KEYCODE_B -> workspace.cycleBackground();
            case KeyEvent.KEYCODE_C -> workspace.clearCache();
            case KeyEvent.KEYCODE_H -> help();
            case KeyEvent.KEYCODE_F5 -> { if(available()) load(new ArrayList<>(sources),true,false,false); }
            case KeyEvent.KEYCODE_1,KeyEvent.KEYCODE_2,KeyEvent.KEYCODE_3 -> {
                workspace.sort=(key==KeyEvent.KEYCODE_1?"name":key==KeyEvent.KEYCODE_2?"mtime":"url")+(event.isShiftPressed()?"-reverse":""); workspace.relayout(true);
            }
            case KeyEvent.KEYCODE_SLASH -> { search.requestFocus(); ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(search,0); }
            case KeyEvent.KEYCODE_ESCAPE -> { onBackPressed(); return true; }
            case KeyEvent.KEYCODE_FORWARD_DEL -> { workspace.removed.addAll(workspace.selected); workspace.selected.clear(); workspace.relayout(true); }
            default -> { return super.dispatchKeyEvent(event); }
        }
        workspace.update(); return true;
    }
}
