package com.hrirake.ninesols.installer;

import android.app.Activity;
import android.os.Build;
import android.util.Log;
import android.view.*;

/** Explicit player FPS requests; never changes saved preferences or pixel size. */
final class PlayerDisplayMode implements SurfaceHolder.Callback {
    static final class Mode {
        final int id,width,height;final float hz;
        Mode(int id,int width,int height,float hz){this.id=id;this.width=width;this.height=height;this.hz=hz;}
        Mode(Display.Mode mode){this(mode.getModeId(),mode.getPhysicalWidth(),mode.getPhysicalHeight(),mode.getRefreshRate());}
    }
    private final Activity activity;
    private volatile int requested=-1;
    private boolean closed;
    private SurfaceView surfaceView;
    private float hint;

    PlayerDisplayMode(Activity activity){this.activity=activity;}
    static boolean valid(Mode mode){
        return mode!=null&&mode.width>0&&mode.height>0&&mode.hz>0&&
            !Float.isNaN(mode.hz)&&!Float.isInfinite(mode.hz);
    }
    static float achievable(float refresh,int fps){
        if(fps<=0)return refresh;
        // Score nominal multiples within 0.1% symmetrically. A panel reporting
        // 120.06 Hz should score like 119.94 Hz, not like a 40 FPS fallback.
        double intervals=(double)refresh/fps;
        double nearest=Math.rint(intervals);
        if(Math.abs(intervals-nearest)<=nearest*.001)intervals=nearest;
        return refresh/(float)Math.max(1,Math.ceil(intervals));
    }
    static Mode select(Mode current,Mode[] supported,int fps){
        Mode best=valid(current)?current:null;
        if(supported==null||current==null)return best;
        for(Mode mode:supported){
            if(!valid(mode)||mode.width!=current.width||mode.height!=current.height)continue;
            float score=achievable(mode.hz,fps),previous=best==null?-1:achievable(best.hz,fps);
            // Off selects maximum native refresh. Fixed caps prefer a mode
            // that divides evenly, then the lowest refresh giving that FPS.
            if(best==null||(fps<=0?mode.hz>best.hz:
                score>previous+.15f||(Math.abs(score-previous)<=.15f&&mode.hz<best.hz-.15f)))
                best=mode;
        }
        return best;
    }
    int request(int fps){
        requested=Math.max(0,fps);
        Mode selected=null;
        try{
            Display display=activity.getWindowManager().getDefaultDisplay();
            Mode current=new Mode(display.getMode());Display.Mode[] raw=display.getSupportedModes();
            Mode[] supported=new Mode[raw.length];
            for(int i=0;i<raw.length;i++)supported[i]=new Mode(raw[i]);
            selected=select(current,supported,requested);
        }catch(RuntimeException e){Log.w("HrirakeFPS","Cannot query display modes",e);}
        final Mode mode=selected;final int target=requested;
        activity.runOnUiThread(()->{
            // Discard an obsolete request queued before a newer selection.
            if(!closed&&requested==target)apply(mode,target);
        });
        // Never send Unity -1 for Off: on Android that is the default 30 FPS.
        return target>0?target:valid(mode)?Math.max(1,(int)Math.ceil(mode.hz)):60;
    }
    void reapply(){if(requested>=0&&!closed)request(requested);}
    void apply(Mode mode,int fps){
        hint=fps>0?fps:valid(mode)?mode.hz:60;
        WindowManager.LayoutParams params=activity.getWindow().getAttributes();
        int id=valid(mode)?mode.id:0;
        if(params.preferredDisplayModeId!=id||Math.abs(params.preferredRefreshRate-hint)>.01f){
            params.preferredDisplayModeId=id;params.preferredRefreshRate=hint;
            activity.getWindow().setAttributes(params);
        }
        SurfaceView found=findSurface(activity.findViewById(android.R.id.content));
        if(found!=surfaceView){
            if(surfaceView!=null)surfaceView.getHolder().removeCallback(this);
            surfaceView=found;
            if(surfaceView!=null)surfaceView.getHolder().addCallback(this);
        }
        if(surfaceView!=null)applySurfaceHint(surfaceView.getHolder().getSurface(),hint);
        Log.i("HrirakeFPS","Requested="+(fps==0?"Off/native":fps)+" displayMode="+id+
            " refresh="+(valid(mode)?mode.hz:0)+" surfaceHint="+hint);
    }
    static SurfaceView findSurface(View view){
        if(view instanceof SurfaceView)return (SurfaceView)view;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                SurfaceView found=findSurface(group.getChildAt(i));if(found!=null)return found;
            }
        }
        return null;
    }
    static void applySurfaceHint(Surface surface,float fps){
        if(Build.VERSION.SDK_INT<30||surface==null||!surface.isValid())return;
        try{surface.setFrameRate(fps,Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);}
        catch(RuntimeException e){Log.w("HrirakeFPS","Surface frame-rate hint unavailable",e);}
    }
    @Override public void surfaceCreated(SurfaceHolder holder){
        if(!closed)applySurfaceHint(holder.getSurface(),hint);
    }
    @Override public void surfaceChanged(SurfaceHolder holder,int format,int width,int height){
        if(!closed)applySurfaceHint(holder.getSurface(),hint);
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder){/* Reapply when Unity recreates its surface. */}
    void close(){
        closed=true;
        if(surfaceView!=null)surfaceView.getHolder().removeCallback(this);
        surfaceView=null;
    }
}
