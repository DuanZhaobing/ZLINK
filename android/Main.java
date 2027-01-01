package dev.zlink;

import android.app.Activity;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.*;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.SocketFactory;

public class Main extends Activity {
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final List<List<Camera.Photo>> pages = new ArrayList<>();
    private final Gallery.Selection active = new Gallery.Selection();
    private final Gallery<Bitmap> gallery = new Gallery<>(12<<20,48,Bitmap::getAllocationByteCount);
    private boolean thumbBusy, checkingLink, offline;
    private final LinkGuard guard=new LinkGuard();
    private final Runnable linkTick=this::checkLink;
    private CheckBox keepLink;
    private Button restoreLink;
    private String previousMetrics="";
    private volatile Camera camera;
    private SharedPreferences prefs;
    private LinearLayout grid, top, controls, meter, root, wifiActions;
    private final Deque<String> history = new ArrayDeque<>();
    private ProgressBar bar, batchBar;
    private LinearLayout batchLine;
    private TextView rate, batchRate;
    private ScrollView scroll;
    private Button connect, back, next, all, save, watch, chooseWifi, disconnectButton;
    private TextView status, title, wifiState, empty;
    private LinearLayout welcome, formats;
    private Button reviewSelection;
    private final List<Button> tiles = new ArrayList<>();
    private Camera.Format filter = Camera.Format.ALL;
    private EditText address;
    private int page;
    private boolean busy, importing;
    private volatile boolean pauseRequested;
    private LinearLayout pendingRow;
    private Button resume;
    private int outstanding;
    private static final String BATCH="manual-v1", DONE="manual-done", BATCH_SIZE="manual-count";
    private static final int YELLOW = 0xffffd748, BG = 0xff121413, PANEL = 0xff2b302e, WHITE = 0xfff7f7f2;
    private int dp(int n) { return Math.round(getResources().getDisplayMetrics().density*n); }
    private LinearLayout row(boolean vertical) {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }
    private void add(LinearLayout row, View view, int h, float weight) {
        boolean vertical = row.getOrientation() == LinearLayout.VERTICAL;
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(vertical ? -1 : 0, h<0 ? h : dp(h), weight);
        p.setMargins(dp(3),dp(3),dp(3),dp(3));
        row.addView(view,p);
    }
    private TextView label(String s, int size, int color) {
        TextView v = new TextView(this);
        v.setText(s); v.setTextSize(size); v.setTextColor(color);
        return v;
    }
    private void tint(Button b, boolean highlight) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(highlight ? YELLOW : PANEL); d.setCornerRadius(dp(10));
        b.setBackgroundTintList(null); b.setBackground(d);
        b.setTextColor(highlight ? BG : WHITE);
    }
    private Button button(String s, boolean main, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextSize(14); b.setPadding(0,0,0,0);
        tint(b, main); b.setOnClickListener(listener);
        return b;
    }

    public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("zlink",MODE_PRIVATE);
        if (!prefs.contains("uuid")) prefs.edit().putString("uuid",UUID.randomUUID().toString()).apply();
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        root = row(true);
        root.setBackgroundColor(BG);
        title = label("ZLink   /   相机快传",23,WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout header=row(false);
        add(header,title,-2,2);
        add(header,button("诊断",false,v->diagnostics()),48,.65f);
        disconnectButton=button("断开",false,v->disconnect());
        add(header,disconnectButton,48,.65f);
        add(root,header,-2,0);
        welcome = row(true);
        GradientDrawable panel = new GradientDrawable();
        panel.setColor(PANEL);
        panel.setCornerRadius(dp(16));
        welcome.setBackground(panel);
        welcome.setPadding(dp(15),dp(14),dp(15),dp(14));
        TextView brand = label("NIKON   /   Z50II",13,YELLOW);
        brand.setLetterSpacing(.1f);
        add(welcome,brand,-2,0);
        TextView heading = label("连接相机",26,WHITE);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        add(welcome,heading,-2,0);
        add(welcome,label("在相机「连接至智能设备」中开启 Wi-Fi，再选择相机热点。若系统提示无互联网，请保持连接。",15,0xffd4d8d6),-2,0);
        wifiState=label("",13,YELLOW);
        add(welcome,wifiState,-2,0);
        top = row(false);
        address = new EditText(this);
        address.setText(prefs.getString("ip","192.168.1.1"));
        address.setSingleLine(true); address.setTextColor(WHITE);
        address.setBackgroundTintList(ColorStateList.valueOf(YELLOW));
        address.setContentDescription("相机 IP 地址");
        connect = button("连接相机",false,v -> connect());
        add(top,address,48,1.65f); add(top,connect,48,1);
        chooseWifi=button("选 Wi-Fi 并连接",false,v->choose());
        wifiActions=row(false);
        add(wifiActions,chooseWifi,48,1);
        add(wifiActions,button("自动识别热点",true,v->checkWifi(true)),48,1);
        status = label("直连相机热点后，确认地址即可连接。",14,0xffc2c9c6);
        status.setMaxLines(3);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        add(root,status,-2,0);
        restoreLink=button("已连回相机 Wi-Fi · 恢复连接",true,v->restoreLink());
        add(root,restoreLink,48,0);
        batchLine = row(false);
        batchBar = new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        batchBar.setMax(1000);
        batchBar.setProgressTintList(ColorStateList.valueOf(WHITE));
        batchRate = label("",13,WHITE);
        add(batchLine,batchBar,18,1); batchLine.addView(batchRate); add(root,batchLine,-2,0);
        batchLine.setVisibility(View.GONE);
        meter = row(false);
        bar = new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setProgressTintList(ColorStateList.valueOf(YELLOW));
        rate = label("",13,YELLOW);
        add(meter,bar,20,1); meter.addView(rate); add(root,meter,-2,0);
        meter.setVisibility(View.GONE);
        pendingRow=row(false);
        resume=button("继续上次",false,v->confirmResume());
        add(pendingRow,resume,44,2);
        add(pendingRow,button("清除任务",false,v->confirmDiscard()),44,1);
        outstanding=left();
        scroll = new ScrollView(this);
        LinearLayout content = row(true);
        scroll.addView(content);
        add(root,scroll,0,1);
        add(content,welcome,-2,0);
        add(content,wifiActions,-2,0);
        add(content,top,-2,0);
        guard.enabled=prefs.getBoolean("keep-link",false);
        keepLink=new CheckBox(this);
        keepLink.setText("前台保持连接\n连接后保持亮屏，每 20 秒检查空闲连接，耗电增加");
        keepLink.setTextSize(14);
        keepLink.setTextColor(WHITE);
        keepLink.setButtonTintList(ColorStateList.valueOf(YELLOW));
        keepLink.setMinHeight(dp(48));
        keepLink.setChecked(guard.enabled);
        keepLink.setOnCheckedChangeListener((v,checked)->{
            guard.enabled=checked;
            prefs.edit().putBoolean("keep-link",checked).apply();
            updateGuard();
        });
        add(content,keepLink,-2,0);
        add(content,pendingRow,-2,0);
        formats=row(false);
        for(Camera.Format choice:Camera.Format.values()) {
            Button b=button(choice.label,false,v->{
                if(busy || polling!=null) return;
                filter=choice;
                rebuildGrid();
                refresh();
            });
            formats.addView(b,new LinearLayout.LayoutParams(0,dp(44),1));
        }
        add(content,formats,-2,0);
        reviewSelection=button("查看已选",false,v->reviewSelection());
        add(content,reviewSelection,48,0);
        empty=label("本页没有匹配的照片，可切换格式或翻页。",14,0xffc2c9c6);
        add(content,empty,-2,0);
        grid=row(true);
        add(content,grid,-2,0);
        controls = row(false);
        back = button("上一页",false,v -> load(page-1));
        all = button("全选本页",false,v -> {
            List<Camera.Photo> shown=filter.filter(pages.get(page));
            if(active.containsAll(shown)) active.removeAll(shown);
            else active.addAll(shown);
            repaintSelection();
            refresh();
        });
        next = button("下一页",false,v -> load(page+1));
        add(controls,back,46,1); add(controls,all,46,1.35f); add(controls,next,46,1);
        add(controls,button("刷新图库",false,v->confirmReload()),46,1.25f);
        add(root,controls,-2,0);
        save = button("保存到相册",true,v -> savePressed());
        LinearLayout bottom = row(false);
        add(bottom,save,48,1.3f);
        watch = button("拍完自动传 JPEG",false,v -> toggleWatching());
        add(bottom,watch,48,1); add(root,bottom,-2,0);
        setContentView(root); adapt(); refresh();
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        adapt();
    }
    private int columns() { return Math.max(2,getResources().getConfiguration().screenWidthDp/175); }
    private void adapt() {
        boolean compact=getResources().getConfiguration().screenHeightDp<480;
        int edge=dp(compact?2:12);
        root.setPadding(dp(12),edge,dp(12),edge);
        title.setTextSize(compact?17:21);
        status.setMinLines(compact?1:2);
        status.setMaxLines(compact?2:3);
        rebuildGrid();
    }
    private void clearTiles() {
        tiles.clear();
        gallery.show(Collections.emptyList());
        grid.removeAllViews();
    }
    private void rebuildGrid() {
        for(int i=0;i<grid.getChildCount();i++) ((LinearLayout)grid.getChildAt(i)).removeAllViews();
        grid.removeAllViews();
        for(Button b:tiles) {
            Camera.Photo photo=(Camera.Photo)b.getTag();
            if(filter.includes(photo)) {
                paint(b,photo,active.contains(photo));
                place(b);
            }
        }
    }
    @Override protected void onResume() {
        super.onResume();
        guard.foreground=true;
        updateWifiState();
        updateGuard();
        requestThumbnail();
    }
    @Override protected void onPause() {
        guard.leave(camera!=null && !pages.isEmpty() && !offline);
        updateGuard();
        super.onPause();
    }

    private void updateGuard() {
        boolean linked=camera!=null && !pages.isEmpty() && !offline;
        boolean working=busy || polling!=null;
        boolean light=guard.keepScreen(linked,working);
        keepScreen(getWindow(),light);
        if(viewer!=null) keepScreen(viewer.getWindow(),light);
        root.removeCallbacks(linkTick);
        long delay=guard.delay(android.os.SystemClock.elapsedRealtime(),linked,
            !working && !thumbBusy && !checkingLink);
        if(delay>=0) root.postDelayed(linkTick,delay);
    }
    private static void keepScreen(Window window,boolean light) {
        int flag=WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        boolean current=(window.getAttributes().flags & flag)!=0;
        if(current!=light) window.setFlags(light?flag:0,flag);
    }
    private void checkLink() {
        Camera c=camera;
        if(c==null || busy || polling!=null || offline || !guard.foreground || thumbBusy || checkingLink) return;
        boolean wake=guard.beginCheck();
        checkingLink=true;
        worker.execute(()->{
            if(camera!=c) return;
            if(!guard.foreground) {
                runOnUiThread(()->{
                    if(camera!=c) return;
                    checkingLink=false;
                    updateGuard();
                });
                return;
            }
            try {
                boolean ready=c.checkLink();
                runOnUiThread(()->{
                    if(camera!=c) return;
                    checkingLink=false;
                    if(wake) record(ready?"返回前台 · 相机会话正常":"返回前台 · 相机忙");
                    updateGuard();
                    requestThumbnail();
                });
            } catch(Exception failure) {
                runOnUiThread(()->{
                    if(camera!=c) return;
                    checkingLink=false;
                    record((wake?"返回前台":"空闲检查")+" · "+c.report(failure));
                    if(busy || polling!=null) return; // The queued operation owns recovery.
                    if(c.canRestoreLink()) showLinkLoss(c,failure);
                    else error(c,failure);
                });
            }
        });
    }
    private void showLinkLoss(Camera c,Exception failure) {
        offline=true;
        lastFailure=c.report(failure)+"\n建议 · 半按快门唤醒机身，确认热点已恢复，再连接原机";
        if(viewer!=null) viewer.dismiss();
        end("相机连接中断 · 已保留选片\n半按快门唤醒相机。若热点未出现，请在机身重新开启 Wi-Fi。");
    }
    private void restoreLink() {
        Camera c=camera;
        if(!offline || c==null || busy || polling!=null || !guard.foreground) return;
        begin("正在核对原机并恢复连接…");
        worker.execute(()->{
            try {
                c.recover(n->retry(c,n),c::checkLink);
                runOnUiThread(()->{
                    if(camera!=c) return;
                    offline=false;
                    lastFailure=null;
                    record("已核对原机 · 恢复连接");
                    end(pausedWatch==null?"已恢复连接 · 已保留选片":"已恢复连接 · 可点「继续自动传」");
                });
            } catch(Exception failure) {
                runOnUiThread(()->{
                    if(camera!=c) return;
                    if(c.canRestoreLink()) showLinkLoss(c,failure);
                    else error(c,failure);
                });
            }
        });
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if(level>=TRIM_MEMORY_RUNNING_LOW) gallery.trim();
    }
    private void updateWifiState() {
        int count;
        try { count=wifiNetworks().size(); }
        catch(SecurityException ignored) {
            wifiState.setText("无法读取 Wi-Fi 状态，请在系统设置中检查连接");
            return;
        }
        wifiState.setText(count==0 ? "等待加入 Wi-Fi" : count==1 ? "已连接 Wi-Fi  ·  请确认是相机热点" : "检测到多个 Wi-Fi  ·  请仅保留相机热点");
    }
    private void record(String line) {
        if(history.size()==6) history.removeFirst();
        history.addLast(line);
    }

    private void enabled(Button b, boolean yes) { b.setEnabled(yes); b.setAlpha(yes?1:.38f); }
    private void refresh() {
        if(camera==null || pages.isEmpty()) { checkingLink=false; offline=false; }
        updateGuard();
        boolean linked = camera != null && !pages.isEmpty();
        boolean ready = linked && !offline && !busy && polling==null;
        restoreLink.setVisibility(offline && !busy ? View.VISIBLE : View.GONE);
        keepLink.setVisibility(offline || busy || polling!=null ? View.GONE : View.VISIBLE);
        grid.setVisibility(offline ? View.GONE : View.VISIBLE);
        welcome.setVisibility(linked || busy ? View.GONE : View.VISIBLE);
        top.setVisibility(linked || busy ? View.GONE : View.VISIBLE);
        controls.setVisibility(ready ? View.VISIBLE : View.GONE);
        save.setVisibility(linked && !offline && polling==null ? View.VISIBLE : View.GONE);
        watch.setText(polling!=null?"暂停自动传图":pausedWatch!=null?"继续自动传":"拍完自动传 JPEG");
        tint(watch,polling!=null);
        watch.setVisibility(linked && !offline ? View.VISIBLE : View.GONE);
        wifiActions.setVisibility(linked || busy ? View.GONE : View.VISIBLE);
        disconnectButton.setVisibility(camera == null ? View.GONE : View.VISIBLE);
        enabled(chooseWifi,!busy && polling==null);
        enabled(disconnectButton,camera!=null);
        enabled(watch,ready || polling!=null);
        enabled(connect,!busy && polling==null);
        address.setEnabled(!busy && polling==null);
        enabled(back,ready && page>0);
        enabled(next,ready && (page+1<pages.size() || camera.cursor>0));
        List<Camera.Photo> shown=ready ? filter.filter(pages.get(page)) : Collections.emptyList();
        formats.setVisibility(ready ? View.VISIBLE : View.GONE);
        empty.setVisibility(ready && shown.isEmpty() ? View.VISIBLE : View.GONE);
        for(Camera.Format format:Camera.Format.values()) {
            Button b=(Button)formats.getChildAt(format.ordinal());
            if(b.isSelected()!=(format==filter)) {
                b.setSelected(format==filter);
                tint(b,format==filter);
            }
        }
        enabled(all,!shown.isEmpty());
        all.setText(!shown.isEmpty() && active.containsAll(shown) ? "取消本页" : "全选本页");
        reviewSelection.setVisibility(ready && !active.isEmpty() ? View.VISIBLE : View.GONE);
        if(ready && !active.isEmpty()) {
            int hidden=hiddenCount(shown);
            reviewSelection.setText("查看已选 "+active.size()+" 张 · "+sizeText(active.bytes())+
                (hidden>0 ? " · 未显示 "+hidden+" 张" : ""));
        }
        pendingRow.setVisibility(ready && outstanding!=0 ? View.VISIBLE : View.GONE);
        resume.setText(outstanding<0 ? "任务记录损坏" : "继续上次 · "+outstanding+" 张");
        enabled(resume,outstanding>0);
        enabled(save,importing ? !pauseRequested : ready && !active.isEmpty());
        if(importing) {
            save.setText(pauseRequested ? "本张完成后暂停" : "暂停传输");
            return;
        }
        save.setText(active.isEmpty() ? "保存到相册" : "保存到相册   ·   "+active.size()+" 张");
        if(ready) requestThumbnail();
    }
    private void reviewSelection() {
        if(busy || polling!=null || active.isEmpty()) return;
        Gallery.Review review=new Gallery.Review(active);
        CharSequence[] labels=new CharSequence[review.photos.size()];
        for(int i=0;i<labels.length;i++) {
            Camera.Photo p=review.photos.get(i);
            labels[i]=p.name+"  ·  "+sizeText(p.size);
        }
        new android.app.AlertDialog.Builder(this)
            .setTitle("跨页已选 · "+labels.length+" 张")
            .setMultiChoiceItems(labels,review.keep,(d,i,on)->review.keep[i]=on)
            .setPositiveButton("应用选择",(d,w)->{
                review.apply(active);
                repaintSelection();
                refresh();
            })
            .setNeutralButton("清空选择",(d,w)->{active.clear(); repaintSelection(); refresh();})
            .setNegativeButton("取消",null).show();
    }
    private void toggle(Button b, Camera.Photo p, boolean on) {
        if (busy || polling!=null) return;
        if(on) active.add(p); else active.remove(p);
        paint(b,p,on);
        refresh();
    }
    private void paint(Button b,Camera.Photo p,boolean on) {
        tint(b,on);
        b.setSelected(on);
        b.setContentDescription(p.name+(on ? "，已选择" : "，未选择")+"，长按预览");
        String state=gallery.image(p)!=null?"":gallery.loaded(p)?" · 无缩略图":" · 加载中";
        b.setText((on?"✓  ":"")+p.name+"\n"+sizeText(p.size)+state);
    }
    private void begin(String s) {
        busy = true; status.setText(s); refresh();
    }
    private void end(String s) {
        meter.setVisibility(View.GONE);
        batchLine.setVisibility(View.GONE);
        importing=false;
        outstanding=left();
        busy = false; status.setText(s); refresh();
    }
    private void error(Camera c, Exception e) {
        c.close();
        runOnUiThread(()->{
            if (camera!=c) return;
            if(polling!=null) cancelPolling();
            previousMetrics=metrics(c);
            gallery.reset();
            camera=null; pausedWatch=null; active.clear(); clearTiles(); pages.clear();
            lastFailure=c.report(e)+"\n建议 · "+Camera.advice(e);
            record(c.report(e));
            title.setText("ZLink   /   相机快传"); connect.setText("连接相机");
            String reason=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
            if(e instanceof java.net.SocketTimeoutException) reason="相机超时，请保持唤醒并检查 Wi-Fi";
            if(e instanceof EOFException) reason="相机已断开，请重连";
            if(e instanceof java.net.ConnectException) reason="相机拒绝连接，请检查地址并退出其他传图软件";
            if(e instanceof SecurityException) reason="系统拒绝访问，请检查网络或媒体权限";
            if(e instanceof java.nio.BufferUnderflowException || e instanceof IllegalArgumentException)
                reason="相机数据或系统参数异常，请核对相机模式";
            end(reason+" · 可点诊断查看阶段");
        });
    }

    // Ask Android to display its Wi-Fi picker. Passwords stay with the OS.
    private static final int PICK=51;
    private final Set<Network> before = new HashSet<>();
    private int ticket;
    private String lastFailure;
    private String lastCheck = "";
    private long connectStart;
    private boolean selecting;

    private Set<Network> wifiNetworks() {
        ConnectivityManager cm=getSystemService(ConnectivityManager.class);
        Set<Network> result=new LinkedHashSet<>();
        for(Network n:cm.getAllNetworks()) {
            NetworkCapabilities caps=cm.getNetworkCapabilities(n);
            if(caps!=null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) result.add(n);
        }
        return result;
    }
    private Network route(String ip) throws IOException {
        java.net.InetAddress target=java.net.InetAddress.getByName(ip);
        ConnectivityManager cm=getSystemService(ConnectivityManager.class);
        Network selected=null;
        for(Network n:wifiNetworks()) {
            LinkProperties properties=cm.getLinkProperties(n);
            if(properties==null) continue;
            for(RouteInfo r:properties.getRoutes()) {
                if(r.isDefaultRoute() || !r.matches(target)) continue;
                if(selected!=null) throw new IOException("有多个 Wi-Fi 可到达该地址，请仅保留相机热点");
                selected=n;
                break;
            }
        }
        if(selected!=null) return selected;
        throw new java.net.NoRouteToHostException("当前 Wi-Fi 无法到达该地址，请选择相机热点并核对 IP");
    }
    private void choose() {
        if(busy || polling!=null) return;
        before.clear();
        try { before.addAll(wifiNetworks()); }
        catch(SecurityException denied) { status.setText("无法读取网络状态，请在设置中连接相机热点"); return; }
        selecting=true;
        ticket++;
        try {
            startActivityForResult(new Intent(android.provider.Settings.Panel.ACTION_WIFI),PICK);
        } catch(ActivityNotFoundException | SecurityException e) {
            try {
                startActivityForResult(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS),PICK);
            } catch(ActivityNotFoundException | SecurityException ignored) {
                selecting=false;
                status.setText("请在系统设置中选择相机热点");
            }
        }
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request!=PICK || !selecting) return;
        selecting=false;
        updateWifiState();
        int id=++ticket;
        status.setText("等待 Wi-Fi 就绪 · 也可直接点击连接相机");
        address.postDelayed(()->afterPick(id,0),350);
    }
    private void afterPick(int id,int count) {
        if(ticket!=id || busy || polling!=null || isDestroyed() || isFinishing()) return;
        String ip=address.getText().toString().trim();
        if(!valid(ip)) {status.setText("请填写相机的局域网 IPv4 地址");return;}
        try {
            Network n=route(ip);
            if(!before.contains(n)) { connect(); return; }
        } catch(SecurityException denied) {
            status.setText("无法读取网络状态，请检查系统设置");
            return;
        } catch(IOException ignored) { }
        if(count<14) address.postDelayed(()->afterPick(id,count+1),400);
        else status.setText("若已连上相机热点，请核对 IP 后点击连接相机");
    }
    private static boolean valid(String ip) {
        return InetAddresses.isNumericAddress(ip) && ip.indexOf(':')<0
            && ip.matches("^(192\\.168\\.|10\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|169\\.254\\.).*");
    }
    private SocketFactory retry(Camera c,int attempt) throws IOException {
        if(camera!=c || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        runOnUiThread(()->{if(camera==c) status.setText("等待 Wi-Fi 和相机 · 重连 "+attempt+" / 2");});
        return connectionRoute(c,c.targetAddress());
    }
    private String metrics(Camera c) {
        return c.metrics()+"\n"+gallery.metrics();
    }
    private void diagnostics() {
        String line=lastFailure!=null?lastFailure:(camera==null?"尚未连接":camera.report(null));
        String wifiCount;
        try { wifiCount=String.valueOf(wifiNetworks().size()); }
        catch(SecurityException denied) { wifiCount="不可读取"; }
        String detail=camera!=null?metrics(camera):previousMetrics;
        String report="ZLink Android 0.13.1 · API "+android.os.Build.VERSION.SDK_INT+
            "\n前台保持连接 "+(guard.enabled?"开":"关")+
            "\nWi-Fi 网络数 "+wifiCount+"\n当前 · "+line+
            (detail.isEmpty()?"":"\n"+(camera==null?"上次连接\n":"")+detail)+
            (lastCheck.isEmpty()?"":"\n"+lastCheck)+
            (history.isEmpty()?"":"\n最近记录\n"+String.join("\n",history));
        android.app.AlertDialog.Builder dialogBuilder=new android.app.AlertDialog.Builder(this);
        if(camera!=null && !offline && !busy && polling==null) {
            dialogBuilder.setNeutralButton("JPEG 自检",(dialog,which)->confirmCheck());
        } else if(camera==null && !busy) {
            dialogBuilder.setNeutralButton("检查 Wi-Fi",(dialog,which)->checkWifi(false));
        }
        dialogBuilder.setTitle("本机连接诊断").setMessage(report)
            .setPositiveButton("复制诊断",(dialog,which)->{
                ClipboardManager clipboard=getSystemService(ClipboardManager.class);
                clipboard.setPrimaryClip(ClipData.newPlainText("ZLink",report));
            }).setNegativeButton("关闭",null).show();
    }
    private String gateway(Network network) {
        LinkProperties links=getSystemService(ConnectivityManager.class).getLinkProperties(network);
        if(links==null) return null;
        Set<String> gateways=new LinkedHashSet<>();
        for(RouteInfo route:links.getRoutes()) {
            java.net.InetAddress gateway=route.getGateway();
            if(route.isDefaultRoute() && gateway instanceof java.net.Inet4Address)
                gateways.add(gateway.getHostAddress());
        }
        return Camera.hotspotAddress(gateways);
    }
    private SocketFactory connectionRoute(Camera c,String ip) throws IOException {
        Network network=route(ip);
        if(c.hotspot) {
            Set<Network> current=wifiNetworks();
            String actual=gateway(network);
            if(current.size()>1 || (actual!=null && !ip.equals(actual)))
                throw new IOException("热点已变化，请重新识别");
            if(!current.contains(network) || actual==null)
                throw new java.net.NoRouteToHostException("正在等待相机热点分配地址，请确认 Wi-Fi");
        }
        return network.getSocketFactory();
    }
    private void checkWifi(boolean discover) {
        if(busy || camera!=null) return;
        ticket++;
        try { showWifi(discover); }
        catch(SecurityException denied) { status.setText("无法读取网络状态，请检查系统设置"); }
    }
    private void showWifi(boolean discover) {
        Set<Network> networks=wifiNetworks();
        Network selected=networks.size()==1 ? networks.iterator().next() : null;
        String gateway=selected==null ? null : gateway(selected);
        String message;
        android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this).setTitle("检查 Wi-Fi");
        if(networks.isEmpty()) message="未检测到 Wi-Fi。请在机身开启热点，加入后选择保持连接。";
        else if(networks.size()>1) message="检测到多个 Wi-Fi，请仅保留相机热点后再试。";
        else if(gateway==null) message="未找到唯一的局域网 IPv4 网关。请按网络详情填写相机地址。";
        else if(discover) {
            dialog.setTitle("已直连相机热点？");
            message="将连接当前 Wi-Fi 网关 "+gateway+" 并核对尼康设备信息。家庭网络请取消并手动输入相机 IP。";
            dialog.setPositiveButton("识别并连接",(d,w)->{
                if(camera!=null || busy) return;
                try {
                    if(!wifiNetworks().equals(Collections.singleton(selected)) || !gateway.equals(gateway(selected))) {
                        status.setText("热点已变化，请重新识别");
                        return;
                    }
                } catch(SecurityException denied) { status.setText("无法读取网络状态，请检查系统设置"); return; }
                connect(gateway,true);
            });
        } else {
            message="当前 Wi-Fi 网关为 "+gateway+"。仅在直连机身热点且确认地址时填入。家庭网络请使用相机实际 IP。";
            dialog.setPositiveButton("仅填入地址",(d,w)->address.setText(gateway));
        }
        dialog.setMessage(message).setNegativeButton("关闭",null).show();
    }
    private void confirmCheck() {
        if(active.size()!=1 || active.iterator().next().raw()) {
            status.setText("自检前请只选一张 JPEG，包括其他页的选择");
            return;
        }
        Camera.Photo photo=active.iterator().next();
        new android.app.AlertDialog.Builder(this).setTitle("单张 JPEG 自检")
            .setMessage("重新读取所选原图和缩略图，试解码后清除临时文件。不写入相册。")
            .setNegativeButton("取消",null)
            .setPositiveButton("开始自检",(d,w)->checkJPEG(photo)).show();
    }
    private void checkJPEG(Camera.Photo photo) {
        Camera c=camera;
        if(c==null || offline || busy || polling!=null || !active.contains(photo)) return;
        lastCheck="";
        begin("自检中 · 核对目录并重新读取 JPEG");
        worker.execute(()->{
            try {
                String result=c.checkJPEG(photo,getCacheDir(),n->retry(c,n),progress(c),file->{
                    BitmapFactory.Options options=new BitmapFactory.Options();
                    options.inJustDecodeBounds=true;
                    BitmapFactory.decodeFile(file.getPath(),options);
                    sample(options,512);
                    Bitmap bitmap=BitmapFactory.decodeFile(file.getPath(),options);
                    if(bitmap==null) return false;
                    bitmap.recycle();
                    return true;
                });
                runOnUiThread(()->{
                    if(camera!=c || isFinishing() || isDestroyed()) return;
                    lastCheck=result;
                    end("JPEG 自检通过 · 未写入相册");
                    diagnostics();
                });
            } catch(Exception e) {
                String failure="JPEG 自检失败 · "+c.report(e);
                runOnUiThread(()->{ if(camera==c) lastCheck=failure; });
                error(c,e);
            }
        });
    }
    private void disconnect() {
        ticket++;
        cancelPolling();
        pausedWatch=null;
        Camera c=camera; camera=null;
        if(c!=null) { previousMetrics=metrics(c); c.close(); }
        gallery.reset();
        active.clear(); pages.clear(); clearTiles();
        title.setText("ZLink   /   相机快传"); connect.setText("连接相机");
        end("已断开 · 保留已保存的照片和可续传的分块");
    }
    private void connect() { connect(address.getText().toString().trim(),false); }
    private void connect(String ip,boolean hotspot) {
        ticket++;
        if(!valid(ip)) {status.setText("请填写相机的局域网 IPv4 地址");return;}
        address.clearFocus();
        getSystemService(android.view.inputmethod.InputMethodManager.class)
            .hideSoftInputFromWindow(address.getWindowToken(),0);
        lastFailure=null;
        lastCheck="";
        previousMetrics="";
        gallery.reset();
        connectStart=System.nanoTime();
        Camera old = camera, c = new Camera(hotspot);
        camera=c; pausedWatch=null; pages.clear(); active.clear(); clearTiles(); page=0; filter=Camera.Format.ALL;
        begin("正在连接 "+ip+" …");
        worker.execute(()->{
            if (old!=null) old.finish();
            try {
                c.connect(n->n==0?connectionRoute(c,ip):retry(c,n),ip,15740,UUID.fromString(prefs.getString("uuid","")));
                runOnUiThread(()->{
                    if (camera!=c) return;
                    address.setText(ip);
                    prefs.edit().putString("ip",ip).apply();
                    record((hotspot?"热点识别及目录 ":"连接及目录 ")+(System.nanoTime()-connectStart)/1000000+" ms · "+c.report(null));
                    title.setText(c.model); connect.setText("重新连接"); load(0);
                });
            } catch(Exception e) { error(c,e); }
        });
    }
    private void confirmReload() {
        Camera c=camera;
        if(c==null || busy || polling!=null) return;
        if(active.isEmpty()) { reload(c); return; }
        new android.app.AlertDialog.Builder(this).setTitle("刷新图库并清空选片？")
            .setMessage("将返回第一页，取消已选的 "+active.size()+" 张。已保存的照片和暂停的任务会保留。")
            .setPositiveButton("刷新图库",(d,w)->reload(c)).setNegativeButton("取消",null).show();
    }
    private void reload(Camera c) {
        if(camera!=c || offline || busy || polling!=null) return;
        begin("正在更新相机目录…");
        worker.execute(()->{
            try {
                c.recover(n->retry(c,n),()->{ c.reload(); return null; });
                runOnUiThread(()->{
                    if(camera!=c) return;
                    pages.clear();
                    gallery.trim();
                    active.clear();
                    filter=Camera.Format.ALL;
                    load(0);
                });
            } catch(Exception e) { error(c,e); }
        });
    }

    private void load(int index) {
        Camera c = camera;
        clearTiles(); page=index;
        begin("读取第 "+(index+1)+" 页…");
        boolean fresh = index == pages.size();
        List<Camera.Photo> found = fresh ? new ArrayList<>() : pages.get(index);
        worker.execute(()->{
            try {
                if(fresh) {
                    int count = 0;
                    while(camera==c && c.cursor>0 && found.size()<12 && ++count<=60) {
                        Camera.Photo item = c.recover(n->retry(c,n),c::next);
                        if(item!=null) found.add(item);
                    }
                }
                runOnUiThread(()->{
                    if(camera!=c) return;
                    if(index==pages.size()) pages.add(found);
                    gallery.show(found);
                    for(Camera.Photo item:found) card(item);
                    scroll.scrollTo(0,0);
                    end("第 "+(index+1)+" 页  ·  "+found.size()+" 张  ·  点选 · 长按预览");
                });
            } catch(Exception e) { error(c,e); }
        });
    }
    // Queue only one wire request. Save, preview and navigation can take the
    // next turn on the same PTP worker without waiting for the entire grid.
    private Button tile(Camera.Photo photo) {
        for(Button b:tiles) if(b.getTag()==photo) return b;
        return null;
    }
    private void requestThumbnail() {
        if(thumbBusy || !guard.foreground || busy || offline || checkingLink || polling!=null || camera==null || pages.isEmpty()) return;
        if(guard.returnPending()) { updateGuard(); return; }
        Camera c=camera;
        Rect viewport=new Rect();
        while(true) {
            Gallery.Request<Bitmap> request=gallery.next(filter,p->{
                Button b=tile(p);
                return b!=null && b.getLocalVisibleRect(viewport);
            });
            if(request==null) { updateGuard(); return; }
            if(request.cached!=null) {
                showThumbnail(request,request.cached);
                continue;
            }
            thumbBusy=true;
            updateGuard();
            worker.execute(()->{
                try {
                    byte[] data=c.recover(n->{
                        if(camera!=c) throw new InterruptedIOException();
                        return connectionRoute(c,c.targetAddress());
                    },()->{
                        try { return c.thumb(request.photo); }
                        catch(Camera.Refused unavailable) { return null; }
                    });
                    Bitmap image=decodeThumbnail(data);
                    runOnUiThread(()->{
                        thumbBusy=false;
                        if(camera==c) showThumbnail(request,image);
                        requestThumbnail();
                    });
                } catch(Exception e) {
                    c.close();
                    runOnUiThread(()->{
                        thumbBusy=false;
                        if(camera==c) error(c,e);
                        else requestThumbnail();
                    });
                }
            });
            return;
        }
    }
    private static Bitmap decodeThumbnail(byte[] data) {
        if(data==null || data.length==0) return null;
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(data,0,data.length,opts);
        if(opts.outWidth<=0 || opts.outHeight<=0) return null;
        sample(opts,512);
        return BitmapFactory.decodeByteArray(data,0,data.length,opts);
    }
    private void showThumbnail(Gallery.Request<Bitmap> request, Bitmap image) {
        if(!gallery.complete(request,image)) return;
        Button b=tile(request.photo);
        if(image!=null) {
            android.graphics.drawable.BitmapDrawable preview=new android.graphics.drawable.BitmapDrawable(getResources(),image);
            float scale=Math.min((float)dp(128)/image.getWidth(),(float)dp(86)/image.getHeight());
            preview.setBounds(0,0,Math.round(image.getWidth()*scale),Math.round(image.getHeight()*scale));
            b.setCompoundDrawables(null,preview,null,null);
        }
        paint(b,request.photo,active.contains(request.photo));
    }

    private static void sample(BitmapFactory.Options opts,int max) {
        opts.inSampleSize = 1;
        while(Math.max(opts.outWidth,opts.outHeight)/opts.inSampleSize > max)
            opts.inSampleSize *= 2;
        opts.inJustDecodeBounds = false;
    }
    private void card(Camera.Photo item) {
        Button b = button("",
            false,v->toggle((Button)v,item,!active.contains(item)));
        b.setOnLongClickListener(v -> {
            if (!busy && polling==null) preview(item,gallery.image(item),b);
            return true;
        });
        b.setMaxLines(2);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.setTag(item); b.setTextSize(12); b.setPadding(dp(4),dp(9),dp(4),dp(6));
        paint(b,item,active.contains(item));
        tiles.add(b);
        if(filter.includes(item)) place(b);
    }
    private void place(View tile) {
        LinearLayout line = grid.getChildCount()==0 ? null : (LinearLayout)grid.getChildAt(grid.getChildCount()-1);
        if(line==null || line.getChildCount()>=columns()) {
            line=row(false);
            line.setWeightSum(columns());
            add(grid,line,-2,0);
        }
        add(line,tile,143,1);
    }

    private void renderBatch(int value, long total) {
        batchLine.setVisibility(View.VISIBLE);
        batchBar.setProgress(value);
        batchRate.setText(" 整批 "+value/10+"% · "+sizeText(total));
    }
    private Camera.Progress progress(Camera c) { return progress(c,null); }
    private Camera.Progress progress(Camera c, Camera.BatchMeter batch) {
        return new Camera.Progress() {
            int previous;
            long time;
            public void received(int position, int total) {
                long now = System.nanoTime(), elapsed = now-time;
                if(time!=0 && position>=previous && elapsed<200000000 && position!=total) return;
                double speed = time==0 || elapsed<=0 ? 0 : Math.max(0,position-previous)*1000.0/elapsed;
                time=now; previous=position;
                int value = (int)(1000L*position/total);
                String text = String.format(Locale.ROOT," 本张 %d%% · %.2f MB/s",value/10,speed);
                int overall = batch==null ? 0 : batch.permille(position);
                runOnUiThread(()->{
                    if(camera!=c || (!busy && polling==null)) return;
                    if(batch!=null) renderBatch(overall,batch.total);
                    meter.setVisibility(View.VISIBLE);
                    bar.setProgress(value);
                    rate.setText(text);
                });
            }
        };
    }
    private android.app.Dialog viewer;

    private void preview(Camera.Photo p, Bitmap thumb, Button tile) {
        Camera c=camera;
        begin("正在读取预览 · "+p.name);
        worker.execute(()->{
            try {
                Camera.Preview preview=c.preview(p,getCacheDir(),n->retry(c,n),progress(c));
                Bitmap image;
                try {
                    ImageDecoder.Source source=ImageDecoder.createSource(preview.original());
                    image=ImageDecoder.decodeBitmap(source,(decoder,info,src)->{
                        android.util.Size size=info.getSize();
                        int max=Math.max(size.getWidth(),size.getHeight());
                        if(max>2048) decoder.setTargetSampleSize(1+(max-1)/2048);
                    });
                } catch(IOException | IllegalArgumentException unsupported) { image=null; }
                Bitmap result=image;
                runOnUiThread(()->{
                    if(camera!=c || isFinishing() || isDestroyed()) { preview.close(); return; }
                    end("点选照片 · 长按预览");
                    showPreview(c,preview,result,thumb,tile);
                });
            } catch(Exception e) { error(c,e); }
        });
    }

    private void showPreview(Camera c, Camera.Preview preview, Bitmap image, Bitmap thumb, Button tile) {
        Camera.Photo photo=preview.photo;
        android.app.Dialog dialog=new android.app.Dialog(this,android.R.style.Theme_Material_NoActionBar);
        viewer=dialog;
        LinearLayout layout=row(true);
        layout.setBackgroundColor(BG);
        layout.setPadding(dp(9),dp(5),dp(9),dp(8));
        LinearLayout header=row(false);
        TextView name=label(photo.name,16,WHITE);
        name.setSingleLine();
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        add(header,name,-2,3);
        add(header,button("关闭",false,v->dialog.dismiss()),48,1);
        add(layout,header,-2,0);
        Bitmap display=image!=null?image:thumb;
        if(display!=null) {
            PhotoViewer view=new PhotoViewer(this,display);
            view.setContentDescription(photo.name+"，双击或双指缩放");
            add(layout,view,0,1);
        } else {
            TextView missing=label("系统无法预览此文件，仍可保存原图",15,WHITE);
            missing.setGravity(Gravity.CENTER);
            add(layout,missing,0,1);
        }
        String hint=image!=null?"双击或双指缩放":thumb!=null?"仅显示缩略图":"无法解码";
        TextView caption=label(sizeText(photo.size)+"  ·  "+hint,13,0xffc2c9c6);
        caption.setGravity(Gravity.CENTER);
        add(layout,caption,-2,0);
        LinearLayout actions=row(false);
        add(actions,button(active.contains(photo)?"取消选择":"选择原图",false,v->{
            if(camera==c) toggle(tile,photo,!active.contains(photo));
            dialog.dismiss();
        }),48,1);
        add(actions,button("保存这张",true,v->{
            if(camera!=c || busy || polling!=null) { dialog.dismiss(); return; }
            // Hand the original to the worker. Ordinary close/back releases it here instead.
            dialog.setOnDismissListener(null);
            dialog.dismiss();
            viewer=null;
            savePreview(c,preview);
        }),48,1);
        add(layout,actions,-2,0);
        dialog.setContentView(layout);
        dialog.setOnDismissListener(d->{ preview.close(); if(viewer==dialog) viewer=null; });
        dialog.show();
        updateGuard();
    }

    private void savePreview(Camera c, Camera.Preview preview) {
        begin("正在保存预览原图…");
        worker.execute(()->{
            try (Camera.Preview owned=preview) {
                if(camera!=c) return;
                Camera.Photo photo=owned.photo;
                boolean exists=alreadySaved(c,photo);
                if(!exists) publish(c,photo,owned.original());
                runOnUiThread(()->{
                    if(camera!=c) return;
                    active.remove(photo);
                    repaintSelection();
                    record("预览保存 · "+(exists?"跳过":"成功"));
                    end(exists?"已在相册 · 跳过重复保存":"已保存原图 · Pictures/ZLink");
                });
            } catch(Exception e) {
                runOnUiThread(()->{
                    if(camera!=c) return;
                    record("预览保存失败 · "+e.getClass().getSimpleName());
                    end("未能保存，请检查可用空间后重新预览");
                });
            }
        });
    }

    private static String sizeText(long size) {
        if(size>=1000000000) return String.format(Locale.ROOT,"%.2f GB",size/1e9);
        if(size>=1000000) return String.format(Locale.ROOT,"%.2f MB",size/1e6);
        if(size>=1000) return String.format(Locale.ROOT,"%.1f KB",size/1e3);
        return size+" B";
    }
    private static UUID cacheId(Camera c, Camera.Photo photo) {
        return UUID.nameUUIDFromBytes(c.cacheIdentity(photo).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private boolean alreadySaved(Camera c, Camera.Photo photo) throws IOException {
        ContentResolver cr = getContentResolver();
        String legacyKey = c.model+"/"+photo.key();
        String key = "saved/"+cacheId(c,photo);
        String old = prefs.getString(key,prefs.getString(legacyKey,null));
        if(old!=null) {
            try (android.os.ParcelFileDescriptor fd = cr.openFileDescriptor(Uri.parse(old),"r")) {
                if(fd!=null && fd.getStatSize()==photo.size) return true;
            } catch(FileNotFoundException | SecurityException ignored) { }
        }
        return false;
    }
    // A local MediaStore failure leaves the PTP session usable. In contrast, a
    // failure during the wire transfer may leave a partially consumed response.
    private static final class AlbumFailure extends IOException {
        AlbumFailure(Exception cause) {
            super("相册写入失败，请检查手机可用空间和媒体权限",cause);
        }
    }
    private boolean store(Camera c, Camera.Photo photo, Camera.BatchMeter batch) throws IOException {
        try {
            if(alreadySaved(c,photo)) return false;
        } catch(IOException | SecurityException | android.database.SQLException e) {
            throw new AlbumFailure(e);
        }
        File file = new File(getCacheDir(),cacheId(c,photo)+".part");
        c.recover(n->retry(c,n),()->{ c.cache(photo,file,progress(c,batch));return null; });
        try {
            publish(c,photo,file);
        } catch(IOException | SecurityException | IllegalArgumentException | android.database.SQLException e) {
            throw new AlbumFailure(e);
        }
        if(!file.delete()) android.util.Log.w("ZLink","Temporary image retained in cache");
        return true;
    }
    private void publish(Camera c, Camera.Photo photo, File file) throws IOException {
        ContentResolver cr = getContentResolver();
        String key = "saved/"+cacheId(c,photo);
        if(camera!=c) throw new InterruptedIOException("连接已结束");
        if(file.length()!=photo.size) throw new IOException("临时文件不完整");
        c.saving();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME,photo.name);
        values.put(MediaStore.MediaColumns.MIME_TYPE,photo.raw()?"image/x-nikon-nef":"image/jpeg");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,"Pictures/ZLink");
        values.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
        if(uri==null) throw new IOException("无法创建相册文件");
        boolean success=false;
        try {
            try(OutputStream stream = cr.openOutputStream(uri)) {
                if(stream==null) throw new IOException("无法写入相册");
                try(FileInputStream input=new FileInputStream(file)) {
                    byte[] buffer=new byte[131072];
                    int n;
                    while((n=input.read(buffer))!=-1) stream.write(buffer,0,n);
                }
            }
            try(android.os.ParcelFileDescriptor fd=cr.openFileDescriptor(uri,"r")) {
                if(fd==null || (fd.getStatSize()>=0 && fd.getStatSize()!=photo.size))
                    throw new IOException("相册副本长度不符，已取消发布");
            }
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING,0);
            if(cr.update(uri,values,null,null)!=1) throw new IOException("未能保存照片");
            success=true;
            prefs.edit().putString(key,uri.toString()).apply();
        } finally { if(!success) cr.delete(uri,null,null); }
    }
    private Camera.Batch pendingBatch() throws Camera.Batch.Mismatch {
        Camera.Batch batch=Camera.Batch.read(prefs.getString(BATCH,""),prefs.getInt(DONE,0));
        if(batch.size()!=left()) throw new Camera.Batch.Mismatch();
        return batch;
    }
    // Keep UI refresh constant-time even when many handles must be checked.
    private int left() {
        int size=prefs.getInt(BATCH_SIZE,0), done=prefs.getInt(DONE,0);
        return size<0 || done<0 || done>size ? -1 : size-done;
    }
    private void discard() {
        prefs.edit().remove(BATCH).remove(DONE).remove(BATCH_SIZE).apply();
    }
    private void confirmDiscard() {
        new android.app.AlertDialog.Builder(this).setTitle("清除未完成任务？")
            .setMessage("只清除批次记录，保留相机原图、已保存照片和续传分块。")
            .setPositiveButton("清除任务",(d,w)->{ discard(); outstanding=0; refresh(); })
            .setNegativeButton("取消",null).show();
    }
    private void confirmResume() {
        new android.app.AlertDialog.Builder(this).setTitle("继续上次的 "+outstanding+" 张？")
            .setMessage("将核对原机和全部剩余照片，匹配后保存。不会加入本次新选的照片。")
            .setPositiveButton("继续保存",(d,w)->transfer(true)).setNegativeButton("取消",null).show();
    }
    private int hiddenCount(List<Camera.Photo> shown) {
        int hidden=active.size();
        for(Camera.Photo item:shown) if(active.contains(item)) hidden--;
        return hidden;
    }
    private void savePressed() {
        if(importing) { pauseRequested=true; refresh(); return; }
        if(busy || polling!=null || pages.isEmpty() || active.isEmpty()) return;
        int hidden=hiddenCount(filter.filter(pages.get(page)));
        boolean replace=outstanding!=0;
        if(!replace && hidden==0) { transfer(false); return; }
        String message=hidden>0 ? "其中 "+hidden+" 张在其他页或当前筛选外。" : "";
        if(replace) message+="将替换之前未完成的批次记录，保留已保存的照片和续传分块。";
        new android.app.AlertDialog.Builder(this).setTitle("保存全部 "+active.size()+" 张？")
            .setMessage(message)
            .setPositiveButton(replace ? "替换并保存" : "全部保存",(d,w)->transfer(false))
            .setNegativeButton("取消",null).show();
    }
    private void repaintSelection() {
        for(int i=0;i<grid.getChildCount();i++) {
            LinearLayout line=(LinearLayout)grid.getChildAt(i);
            for(int j=0;j<line.getChildCount();j++) {
                Button b=(Button)line.getChildAt(j);
                Camera.Photo photo=(Camera.Photo)b.getTag();
                paint(b,photo,active.contains(photo));
            }
        }
    }
    private void transfer(boolean restoring) {
        Camera c=camera;
        if(c==null || offline || busy || polling!=null) return;
        List<Camera.Photo> chosen = new ArrayList<>(active);
        pauseRequested=false;
        importing=true;
        begin(restoring?"正在核对未完成任务…":"开始传输…");
        worker.execute(()->{
            try {
                Camera.Batch journal=restoring?pendingBatch():Camera.Batch.start(c,chosen);
                List<Camera.Photo> batch=restoring?journal.restore(c,n->retry(c,n),(checked,total)->{
                    if(camera!=c || pauseRequested) return false;
                    if(checked%10==0 || checked+1==total) {
                        String text="核对照片 "+(checked+1)+" / "+total;
                        runOnUiThread(()->{if(camera==c) status.setText(text);});
                    }
                    return true;
                }):chosen;
                if(camera!=c) return;
                if(!prefs.edit().putString(BATCH,journal.encode()).putInt(BATCH_SIZE,journal.size()).putInt(DONE,0).commit())
                    throw new IOException("无法记录传输任务，请检查存储空间");
                int count=0, skipped=0;
                Camera.BatchMeter progress=new Camera.BatchMeter(batch);
                long start=System.nanoTime(), bytes=0;
                for(Camera.Photo item:batch) {
                    if(camera!=c) return;
                    if(pauseRequested) break;
                    String msg = (count+1)+" / "+batch.size()+"   "+item.name;
                    int before=progress.permille(0);
                    runOnUiThread(()->{
                        if(camera!=c) return;
                        status.setText(msg);
                        meter.setVisibility(View.GONE);
                        if(batch.size()>1) renderBatch(before,progress.total);
                    });
                    if(store(c,item,batch.size()>1?progress:null)) bytes+=item.size; else skipped++;
                    progress.finish(item);
                    count++;
                    if(journal.size()>0) prefs.edit().putInt(DONE,count).apply();
                    runOnUiThread(()->{ if(camera==c) active.remove(item); });
                }
                boolean paused=count<batch.size();
                if(!paused) discard();
                String report=String.format(Locale.ROOT,"已存 %d 张 · 跳过 %d 张 · %.2f MB/s",
                    count-skipped,skipped,bytes*1000.0/Math.max(1,System.nanoTime()-start));
                String result=paused ? report+"\n已暂停 · 剩余 "+(batch.size()-count)+" 张"+
                    (journal.size()==0?" · 无机身标识，请在本次连接内继续":"") : report+"\nPictures/ZLink";
                runOnUiThread(()->{
                    if(camera!=c) return;
                    repaintSelection();
                    record((paused?"暂停 · ":"保存 · ")+c.report(null));
                    end(result);
                });
            } catch(CancellationException e) {
                runOnUiThread(()->{if(camera==c) end("已停止核对 · 任务已保留");});
            } catch(Camera.Batch.Mismatch e) {
                runOnUiThread(()->{if(camera==c) end(e.getMessage()+" · 任务已保留");});
            } catch(AlbumFailure e) {
                runOnUiThread(()->{
                    if(camera!=c) return;
                    repaintSelection();
                    record("手动传图暂停 · 相册异常");
                    end(e.getMessage()+(left()>0?"\n处理后点「继续上次」":"\n处理后请再次保存所选照片"));
                });
            } catch(Exception e) { error(c,e); }
        });
    }

    private ScheduledFuture<?> polling;
    private volatile int generation;
    private AutoTask autoTask;
    private Camera.Watch pausedWatch;

    private void cancelPolling() {
        generation++;
        if(polling!=null) polling.cancel(false);
        polling=null;
        autoTask=null;
        meter.setVisibility(View.GONE);
    }

    // Wait for the worker to finish the current photo before re-enabling the gallery.
    private void pauseWatching(String reason) {
        AutoTask task=autoTask;
        cancelPolling();
        begin("正在暂停 · 等待当前操作结束");
        int token=generation;
        worker.execute(()->{
            Camera.Watch snapshot=task.session.ready()?task.session:null;
            String summary=snapshot==null?"":snapshot.summary();
            runOnUiThread(()->{
                if(camera!=task.device || token!=generation) return;
                pausedWatch=snapshot;
                record("自动传图暂停 · "+summary);
                end(reason+"\n"+summary);
            });
        });
    }
    private void toggleWatching() {
        if(polling!=null) { pauseWatching("已暂停 · 可刷新图库查看新照片"); return; }
        Camera c=camera;
        if(c==null || busy) return;
        if(pausedWatch==null) { startWatching(c,null); return; }
        new android.app.AlertDialog.Builder(this).setTitle("继续自动传图？")
            .setMessage("继续接收会检查待处理文件和暂停期间新拍的 JPEG。选择从现在开始，将跳过这些文件。")
            .setPositiveButton("继续接收",(d,w)->startWatching(c,pausedWatch))
            .setNeutralButton("从现在开始",(d,w)->startWatching(c,null))
            .setNegativeButton("取消",null).show();
    }
    private void startWatching(Camera c, Camera.Watch previous) {
        if(c!=camera || offline || busy || polling!=null) return;
        pausedWatch=null;
        status.setText(previous==null?"正在建立拍摄起点 · 请等待就绪提示":"正在检查暂停期间的新照片…");
        autoTask=new AutoTask(c,++generation,previous);
        polling=worker.scheduleWithFixedDelay(autoTask,0,2,TimeUnit.SECONDS);
        refresh();
    }
    private final class AutoTask implements Runnable {
        final Camera device;
        final int token;
        final Camera.Watch session;
        AutoTask(Camera c, int token, Camera.Watch previous) {
            device=c;
            this.token=token;
            session=previous==null?new Camera.Watch(c,null):previous;
        }
        private boolean running() { return token==generation && camera==device; }
        private boolean receive(Camera.Photo photo) throws IOException {
            String info=session.summary();
            runOnUiThread(()->{
                if(running()) status.setText("正在接收 "+photo.name+"\n"+info);
            });
            return store(device,photo,null);
        }
        @Override public void run() {
            if(!running()) return;
            try {
                session.poll(n->retry(device,n),this::running,this::receive);
                String title=session.waitingForCard()?(session.ready()?"相机写卡中 · 稍后自动重试":"相机忙碌 · 尚未就绪"):
                    session.pendingCount()>0?"等待写卡或处理连拍":
                    session.missedCount()>0?"有文件未传 · 暂停后请刷新图库":"自动传图已就绪 · 请保持前台";
                String msg=title+"\n"+session.summary();
                runOnUiThread(()->{
                    if(!running()) return;
                    meter.setVisibility(View.GONE);
                    status.setText(msg);
                });
            } catch(AlbumFailure e) {
                String summary=session.summary();
                runOnUiThread(()->{
                    if(camera!=device) return;
                    cancelPolling();
                    pausedWatch=session;
                    record("自动传图暂停 · 相册异常 · "+summary);
                    end(e.getMessage()+"\n处理后点「继续自动传」");
                });
            } catch(Camera.Watch.BusyLimit busyCard) {
                runOnUiThread(()->{
                    if(camera!=device) return;
                    cancelPolling();
                    pausedWatch=session.ready()?session:null;
                    record("自动传图暂停 · 目录忙碌");
                    end(busyCard.getMessage());
                });
            } catch(Camera.Watch.Overflow overflow) {
                runOnUiThread(()->{
                    if(camera!=device) return;
                    cancelPolling();
                    record("自动传图 · 超过数量限制");
                    end(overflow.getMessage());
                });
            } catch(Exception e) {
                // A failed in-flight request may have closed the socket even if
                // pause was requested. Never hand a broken session back to the UI.
                String summary=session.summary();
                runOnUiThread(()->{
                    if(camera!=device) return;
                    cancelPolling();
                    record("自动传图中断 · "+summary);
                    error(device,e);
                });
            }
        }
    }

    @Override protected void onStop() {
        super.onStop();
        ticket++;
        if(polling!=null) pauseWatching("已离开前台 · 自动传图已暂停");
    }

    protected void onDestroy() {
        root.removeCallbacks(linkTick);
        generation++; ticket++;
        if(viewer!=null) viewer.dismiss();
        Camera c = camera; camera=null;
        if(c!=null) c.close();
        worker.shutdownNow();
        super.onDestroy();
    }
}
