package dev.zlink.smoke;

import android.app.*;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.lang.reflect.Field;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

// Separate instrumentation APK. No test entry point or loopback exception in the app.
public final class Smoke extends Instrumentation {
    private Activity main;
    private Field viewer;
    private String stage="start";

    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }

    private View find(View view, String key) {
        if(view==null || !view.isShown()) return null;
        if(key.startsWith("@button:")) {
            if(view instanceof Button && ((Button)view).getText().toString().startsWith(key.substring(8))) return view;
        } else if(view instanceof TextView && ((TextView)view).getText().toString().startsWith(key)) return view;
        if(view instanceof EditText && key.equals("@address")) return view;
        if(view instanceof ImageView && key.equals("@photo")) return view;
        if(view instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)view;
            for(int i=0; i<group.getChildCount(); i++) {
                View child=find(group.getChildAt(i),key);
                if(child!=null) return child;
            }
        }
        return null;
    }

    private Window window() {
        try {
            Dialog dialog=(Dialog)viewer.get(main);
            return dialog!=null && dialog.isShowing() ? dialog.getWindow() : main.getWindow();
        } catch(IllegalAccessException e) { throw new AssertionError(e); }
    }
    private View view(String key) { return find(window().getDecorView(),key); }
    private boolean lit() {
        return (window().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)!=0;
    }
    private boolean hasThumbnail(String name) {
        View tile=view(name);
        return tile instanceof Button && ((Button)tile).getCompoundDrawables()[1]!=null;
    }

    private void waitFor(String name, BooleanSupplier test) throws Exception {
        stage=name;
        android.util.Log.i("ZLinkTest",name);
        long limit=SystemClock.elapsedRealtime()+120000;
        do {
            FutureTask<Boolean> check=new FutureTask<>(test::getAsBoolean);
            runOnMainSync(check);
            if(check.get()) return;
            Thread.sleep(250);
        } while(SystemClock.elapsedRealtime()<limit);
        throw new AssertionError("timeout");
    }

    private void click(String label, boolean hold) throws Exception {
        waitFor(label,()->{
            View v=view("@button:"+label);
            if(v==null || !v.isEnabled()) return false;
            return hold ? v.performLongClick() : v.performClick();
        });
    }

    private void capture(String name) throws Exception {
        stage=name;
        waitForIdleSync();
        Thread.sleep(700);
        CountDownLatch latch=new CountDownLatch(1);
        AtomicReference<Bitmap> frame=new AtomicReference<>();
        waitFor(name,()->{
            Window w=window();
            View root=w.getDecorView();
            if(root.getWidth()==0 || root.getHeight()==0) return false;
            Bitmap image=Bitmap.createBitmap(root.getWidth(),root.getHeight(),Bitmap.Config.ARGB_8888);
            PixelCopy.request(w,image,result->{
                if(result==PixelCopy.SUCCESS) frame.set(image);
                latch.countDown();
            },new Handler(Looper.getMainLooper()));
            return true;
        });
        if(!latch.await(30,TimeUnit.SECONDS) || frame.get()==null) throw new AssertionError("PixelCopy");
        try(FileOutputStream out=new FileOutputStream(new File(main.getExternalFilesDir(null),name+".png"))) {
            if(!frame.get().compress(Bitmap.CompressFormat.PNG,100,out)) throw new IOException("PNG");
        }
    }

    private static float scale(ImageView v) {
        float[] values=new float[9];
        v.getImageMatrix().getValues(values);
        return values[0];
    }

    private boolean doubleTap() {
        ImageView image=(ImageView)view("@photo");
        if(image==null || image.getWidth()==0 || image.getHeight()==0) return false;
        float before=scale(image);
        long start=SystemClock.uptimeMillis()-160;
        for(int tap=0;tap<2;tap++) {
            long time=start+tap*100;
            for(int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP}) {
                MotionEvent e=MotionEvent.obtain(time,time+action*35L,action,
                        image.getWidth()/2f,image.getHeight()/2f,0);
                image.dispatchTouchEvent(e);
                e.recycle();
            }
        }
        if(scale(image)<=before) throw new AssertionError("double tap");
        return true;
    }

    @Override public void onStart() {
        Bundle result=new Bundle();
        try {
            Intent launch=new Intent(Intent.ACTION_MAIN).setClassName("dev.zlink.preview","dev.zlink.Main")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            main=startActivitySync(launch);
            viewer=main.getClass().getDeclaredField("viewer");
            viewer.setAccessible(true);
            waitFor("start",()->view("@address")!=null);
            waitFor("idle screen",()->{
                CheckBox keep=(CheckBox)view("前台保持连接");
                if(keep==null) return false;
                keep.setChecked(true);
                return !lit();
            });
            capture("connection");
            waitFor("address",()->{ ((EditText)view("@address")).setText("10.0.2.2"); return true; });
            click("连接相机",false);
            waitFor("gallery",()->lit() && view("第 1 页")!=null && hasThumbnail("DSC_0002.JPG")
                    && hasThumbnail("DSC_0002.NEF") && hasThumbnail("DSC_0001.JPG"));
            waitFor("toggle screen",()->{
                CheckBox keep=(CheckBox)view("前台保持连接");
                keep.setChecked(false);
                if(lit()) throw new AssertionError("screen flag not cleared");
                keep.setChecked(true);
                return lit();
            });
            capture("gallery");
            click("NEF",false);
            waitFor("filter",()->view("DSC_0002.NEF")!=null && view("DSC_0002.JPG")==null);
            click("全选本页",false);
            click("JPEG",false);
            waitFor("hidden selection",()->{
                View review=view("查看已选 1 张");
                return review instanceof Button && ((Button)review).getText().toString().contains("未显示 1 张");
            });
            click("NEF",false);
            click("取消本页",false);
            click("全部",false);
            click("DSC_0002.JPG",true);
            waitFor("preview",()->lit() && view("保存这张")!=null && view("@photo")!=null);
            capture("preview");
            waitFor("zoom",this::doubleTap);
            click("保存这张",false);
            waitFor("saved",()->view("已保存原图")!=null);
            click("DSC_0002.JPG",false);
            click("保存到相册",false);
            waitFor("skip",()->view("已存 0 张 · 跳过 1 张")!=null);
            capture("saved");
            click("断开",false);
            waitFor("disconnect clears screen",()->view("@address")!=null && !lit());
            result.putString("result","ZLINK_ANDROID_OK");
            finish(Activity.RESULT_OK,result);
        } catch(Throwable e) {
            result.putString("failure",stage+" "+e.getClass().getSimpleName());
            android.util.Log.e("ZLinkTest",stage,e);
            finish(Activity.RESULT_CANCELED,result);
        }
    }
}
