package com.hrirake.ninesols.installer;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Window;
import com.unity3d.player.IUnityPlayerLifecycleEvents;
import com.unity3d.player.UnityPlayer;

/**
 * Unity 2022 activity forwarding with a pre-player gate. Android may recreate
 * the game activity directly from Recents after an APK update; it must not
 * initialize Unity against an old expansion file before Bootstrap runs.
 */
public class VerifiedUnityPlayerActivity extends Activity implements IUnityPlayerLifecycleEvents {
    protected UnityPlayer mUnityPlayer;
    private Boolean memoryConstrainedDevice;
    @Override protected void onCreate(Bundle state) {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        super.onCreate(state);
        boolean valid=false;
        try{valid=!PlayerBackupArchive.needsRestore(this)&&InstallerRuntime.get(this).lightweightValid();}
        catch(Exception e){android.util.Log.e("HrirakeInstaller","Resource validation required",e);}
        if(!valid){
            Intent bootstrap=new Intent(this,BootstrapActivity.class);
            bootstrap.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(bootstrap);finish();return;
        }
        PlayerBackupArchive.unityStarted=true;
        mUnityPlayer=new UnityPlayer(this,this);
        setContentView(mUnityPlayer);mUnityPlayer.requestFocus();
    }
    @Override public void onUnityPlayerUnloaded(){moveTaskToBack(true);}
    @Override public void onUnityPlayerQuitted(){}
    @Override protected void onNewIntent(Intent intent){super.onNewIntent(intent);setIntent(intent);if(mUnityPlayer!=null)mUnityPlayer.newIntent(intent);}
    @Override protected void onDestroy(){if(mUnityPlayer!=null)mUnityPlayer.destroy();super.onDestroy();}
    @Override protected void onStart(){super.onStart();if(mUnityPlayer!=null)mUnityPlayer.onStart();}
    @Override protected void onStop(){super.onStop();if(mUnityPlayer!=null)mUnityPlayer.onStop();}
    @Override protected void onPause(){super.onPause();if(mUnityPlayer!=null)mUnityPlayer.onPause();}
    @Override protected void onResume(){super.onResume();if(mUnityPlayer!=null)mUnityPlayer.onResume();}
    @Override public void onLowMemory(){super.onLowMemory();if(mUnityPlayer!=null)mUnityPlayer.lowMemory();}
    @Override public void onTrimMemory(int level){
        super.onTrimMemory(level);
        // Do not wait for the last running-critical warning on a 4 GB-class
        // device. UI_HIDDEN/background levels are not foreground RAM pressure.
        boolean critical=level==TRIM_MEMORY_RUNNING_CRITICAL;
        boolean early=(level==TRIM_MEMORY_RUNNING_LOW||level==TRIM_MEMORY_RUNNING_MODERATE)
            &&isMemoryConstrainedDevice();
        if(mUnityPlayer!=null&&(critical||early))mUnityPlayer.lowMemory();
    }
    private boolean isMemoryConstrainedDevice(){
        if(memoryConstrainedDevice!=null)return memoryConstrainedDevice;
        boolean constrained=false;
        try{
            ActivityManager manager=(ActivityManager)getSystemService(ACTIVITY_SERVICE);
            if(manager!=null){
                ActivityManager.MemoryInfo info=new ActivityManager.MemoryInfo();
                manager.getMemoryInfo(info);
                constrained=info.totalMem>0&&info.totalMem<=4608L*1024*1024;
            }
        }catch(RuntimeException unavailable){/* Unknown RAM keeps existing policy. */}
        memoryConstrainedDevice=constrained;
        return constrained;
    }
    @Override public void onConfigurationChanged(Configuration c){super.onConfigurationChanged(c);if(mUnityPlayer!=null)mUnityPlayer.configurationChanged(c);}
    @Override public void onWindowFocusChanged(boolean focus){super.onWindowFocusChanged(focus);if(mUnityPlayer!=null)mUnityPlayer.windowFocusChanged(focus);}
    @Override public boolean dispatchKeyEvent(KeyEvent event){
        if(mUnityPlayer!=null&&event.getAction()==KeyEvent.ACTION_MULTIPLE)return mUnityPlayer.injectEvent(event);
        return super.dispatchKeyEvent(event);
    }
    @Override public boolean onKeyDown(int code,KeyEvent event){return mUnityPlayer!=null?mUnityPlayer.onKeyDown(code,event):super.onKeyDown(code,event);}
    @Override public boolean onKeyUp(int code,KeyEvent event){return mUnityPlayer!=null?mUnityPlayer.onKeyUp(code,event):super.onKeyUp(code,event);}
    @Override public boolean onTouchEvent(MotionEvent event){return mUnityPlayer!=null?mUnityPlayer.onTouchEvent(event):super.onTouchEvent(event);}
    @Override public boolean onGenericMotionEvent(MotionEvent event){return mUnityPlayer!=null?mUnityPlayer.onGenericMotionEvent(event):super.onGenericMotionEvent(event);}
}
