package com.hrirake.ninesols.installer;

import android.app.Activity;
import android.util.Log;
import android.view.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Explicit player FPS requests; never changes saved preferences or pixel size. */
final class PlayerDisplayMode {
    static final class Mode {
        final int id,width,height;final float hz;
        Mode(int id,int width,int height,float hz){this.id=id;this.width=width;this.height=height;this.hz=hz;}
        Mode(Display.Mode mode){this(mode.getModeId(),mode.getPhysicalWidth(),mode.getPhysicalHeight(),mode.getRefreshRate());}
    }
    private final Activity activity;
    private volatile int requested=-1;
    private volatile boolean closed;
    private final AtomicLong generation=new AtomicLong();
    private final Supplier<Mode> displayQuery;

    PlayerDisplayMode(Activity activity){this(activity,null);}
    PlayerDisplayMode(Activity activity,Supplier<Mode> query){
        this.activity=activity;displayQuery=query==null?this::queryMaximum:query;
    }
    static boolean valid(Mode mode){
        return mode!=null&&mode.width>0&&mode.height>0&&mode.hz>0&&
            !Float.isNaN(mode.hz)&&!Float.isInfinite(mode.hz);
    }
    static Mode maximum(Mode current,Mode[] supported) {
        Mode best=valid(current)?current:null;
        if(supported!=null&&valid(current))for(Mode mode:supported)
            if(valid(mode)&&mode.width==current.width&&mode.height==current.height&&
                    (best==null||mode.hz>best.hz))best=mode;
        return best;
    }
    Mode queryMaximum(){
        Display display=activity.getWindowManager().getDefaultDisplay();
        Mode current=new Mode(display.getMode());Display.Mode[] raw=display.getSupportedModes();
        Mode[] supported=new Mode[raw.length];
        for(int i=0;i<raw.length;i++)supported[i]=new Mode(raw[i]);
        return maximum(current,supported);
    }
    int request(int fps){
        final int target=Math.max(0,fps);
        final long token;
        synchronized(this){token=generation.incrementAndGet();requested=target;}
        Mode selected=null;
        if(target==0)try{selected=displayQuery.get();}
        catch(RuntimeException e){Log.w("HrirakeFPS","Cannot query display modes",e);}
        final Mode mode=selected;
        activity.runOnUiThread(()->{
            if(!closed&&generation.get()==token)apply(mode,target);
        });
        // Unknown native rate leaves Unity's validated fallback in charge.
        return target>0?target:valid(mode)?Math.max(1,(int)Math.ceil(mode.hz)):0;
    }
    void reapply(){
        final int target;final long token;
        synchronized(this){target=requested;token=generation.get();}
        if(target<0||closed)return;
        // Lifecycle restoration clears pins without replacing the latest choice
        // or querying Off again. Unity's focus hook refreshes the actual cap.
        activity.runOnUiThread(()->{
            if(!closed&&generation.get()==token)apply(null,target);
        });
    }
    void apply(Mode mode,int fps){
        // Unity/Swappy selects both cadence and refresh. Release old pins so
        // a second policy cannot override its Surface frame-rate vote.
        WindowManager.LayoutParams params=activity.getWindow().getAttributes();
        if(params.preferredDisplayModeId!=0||params.preferredRefreshRate!=0){
            params.preferredDisplayModeId=0;params.preferredRefreshRate=0;
            activity.getWindow().setAttributes(params);
        }
        Log.i("HrirakeFPS","Requested="+(fps==0?"Off/native":fps)+
            " nativeMaximum="+(valid(mode)?mode.hz:0)+" pacingOwner=Unity");
    }
    void close(){closed=true;generation.incrementAndGet();}
}
