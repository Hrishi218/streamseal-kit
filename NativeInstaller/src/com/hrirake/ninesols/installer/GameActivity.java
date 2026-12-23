package com.hrirake.ninesols.installer;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Full-window Unity surface, including long phones and odd pixel widths.
 * nsv1.4.1 pairs this with horizontal camera expansion and visible-world
 * culling in the managed player. Do NOT ship as an nsv1.3 Java-only patch.
 */
public final class GameActivity extends VerifiedUnityPlayerActivity {
    private Viewport viewport;
    private final int[] origin = new int[2];
    private boolean ignoreTouchStream;
    private ExternalInput externalInput;
    private TouchInputConsent touchInputConsent;
    private PlayerBackupTransfer playerBackup;
    private volatile PlayerDisplayMode displayMode;
    private GestureDetector touchRecoveryGesture;
    private boolean consumeRecoveryTouch, recoveryDetectorUsed;
    private boolean inputPaused, inputFocused = true;

    @Override protected void onCreate(Bundle state) {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        super.onCreate(state);
        if(mUnityPlayer==null)return; // Bootstrap owns incomplete/update installations.
        playerBackup=new PlayerBackupTransfer(this,state);
        externalInput = new ExternalInput(this);
        FrameLayout content = super.findViewById(android.R.id.content);
        if (content == null || mUnityPlayer == null || mUnityPlayer.getParent() != content)
            throw new IllegalStateException("Unexpected Unity player root; cannot apply safe display framing");
        content.removeView(mUnityPlayer);
        viewport = new Viewport(this);
        viewport.addView(mUnityPlayer, new FrameLayout.LayoutParams(-1, -1));
        content.setBackgroundColor(Color.BLACK);
        content.setClipChildren(true);
        content.addView(viewport, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        mUnityPlayer.requestFocus();
        touchInputConsent=new TouchInputConsent(this,externalInput);
        touchRecoveryGesture=new GestureDetector(this,new GestureDetector.SimpleOnGestureListener(){
            @Override public boolean onDown(MotionEvent event){return true;}
            @Override public boolean onDoubleTap(MotionEvent event){
                consumeRecoveryTouch=touchInputConsent!=null&&touchInputConsent.reconsider();
                return consumeRecoveryTouch;
            }
        });
        touchRecoveryGesture.setIsLongpressEnabled(false);
    }

    // Called from Unity's main thread; ExternalInput synchronizes with UI events.
    public float[] externalInputSnapshot() {
        return externalInput == null || touchInputConsent == null ? new float[24] :
            externalInput.snapshot(touchInputConsent);
    }

    // Called only by the port notice; imports are staged, never applied while
    // Unity has cached save metadata or PlayerPrefs.
    public void importPlayerBackup(){runOnUiThread(()->{if(playerBackup!=null)playerBackup.importBackup();});}
    public String playerBackupStatus(){return playerBackup==null?"{\"state\":\"error\",\"message\":\"Backup UI unavailable.\"}":playerBackup.status();}
    public String portDiscordInvite(){return PortLinks.discord(this);}
    public String portTelegramInvite(boolean bugs){return PortLinks.telegram(this,bugs);}
    // JNI enters from Unity's game thread; window/surface changes are posted
    // to the Android UI thread by PlayerDisplayMode.
    public synchronized int requestPlayerFrameRate(int fps){
        if(isFinishing()||isDestroyed())return fps>0?fps:60;
        if(displayMode==null)displayMode=new PlayerDisplayMode(this);
        return displayMode.request(fps);
    }
    @Override protected void onActivityResult(int request,int result,android.content.Intent data){
        if(playerBackup!=null&&playerBackup.result(request,result,data))return;
        super.onActivityResult(request,result,data);
    }
    @Override protected void onSaveInstanceState(Bundle out){
        if(playerBackup!=null)playerBackup.save(out);
        super.onSaveInstanceState(out);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if(externalInput!=null && touchInputConsent!=null && touchInputConsent.allows(event.getDeviceId()) &&
                externalInput.key(event))return true;
        return super.dispatchKeyEvent(event); // Preserve physical keyboard/IME input.
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if(externalInput!=null && touchInputConsent!=null && touchInputConsent.allows(event.getDeviceId()) &&
                externalInput.motion(event))return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        inputPaused=false;
        if(externalInput!=null)externalInput.enabled(inputFocused);
        if(touchInputConsent!=null)touchInputConsent.resume();
        if(displayMode!=null)displayMode.reapply();
    }

    @Override protected void onPause() {
        inputPaused=true;
        resetTouchRecovery();
        if(touchInputConsent!=null)touchInputConsent.pause();
        if(externalInput!=null)externalInput.enabled(false);
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        inputFocused=focus;
        if(!focus)resetTouchRecovery();
        if(externalInput!=null)externalInput.enabled(focus && !inputPaused);
        super.onWindowFocusChanged(focus);
        if(focus&&displayMode!=null)displayMode.reapply();
    }

    @Override protected void onDestroy() {
        if(playerBackup!=null){playerBackup.close();playerBackup=null;}
        if(displayMode!=null){displayMode.close();displayMode=null;}
        resetTouchRecovery();touchRecoveryGesture=null;
        if(touchInputConsent!=null){touchInputConsent.close();touchInputConsent=null;}
        if(externalInput!=null){externalInput.close();externalInput=null;}
        super.onDestroy();
    }

    private void resetTouchRecovery(){
        consumeRecoveryTouch=false;
        // Only a detector that saw eligible input can have state to cancel.
        if(!recoveryDetectorUsed||touchRecoveryGesture==null)return;
        recoveryDetectorUsed=false;
        long now=SystemClock.uptimeMillis();
        MotionEvent cancel=MotionEvent.obtain(now,now,MotionEvent.ACTION_CANCEL,0,0,0);
        try{touchRecoveryGesture.onTouchEvent(cancel);}finally{cancel.recycle();}
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event){
        if(consumeRecoveryTouch){
            if(event.getActionMasked()==MotionEvent.ACTION_UP||
                    event.getActionMasked()==MotionEvent.ACTION_CANCEL)consumeRecoveryTouch=false;
            return true;
        }
        boolean eligible=!inputPaused&&inputFocused&&viewport!=null&&
            touchInputConsent!=null&&touchInputConsent.canReconsider()&&
            event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)&&event.getPointerCount()==1&&
            event.getToolType(0)==MotionEvent.TOOL_TYPE_FINGER;
        if(eligible){
            mUnityPlayer.getLocationInWindow(origin);
            eligible=GameFrame.contains(event.getX(),event.getY(),origin[0],origin[1],
                mUnityPlayer.getWidth(),mUnityPlayer.getHeight());
        }
        if(eligible){
            // Observe at the Activity dispatch boundary: Unity's child consumes
            // touches, so onTouchEvent alone cannot see this escape gesture.
            recoveryDetectorUsed=true;
            touchRecoveryGesture.onTouchEvent(event);
            if(consumeRecoveryTouch)return true;
        }else resetTouchRecovery();
        return super.dispatchTouchEvent(event);
    }

    /**
     * Existing AndroidDisplayResolution asks currentActivity.findViewById(content)
     * for the real drawable window. Return the measured Unity viewport so its
     * aspect-preserving render-size observer sees the actual drawable window,
     * including resize/multiwindow changes rather than physical display size.
     */
    @SuppressWarnings("unchecked")
    @Override public <T extends View> T findViewById(int id) {
        if (id == android.R.id.content && viewport != null) return (T) viewport;
        return super.findViewById(id);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (viewport == null || viewport.getWidth() <= 0) return super.onTouchEvent(event);
        mUnityPlayer.getLocationInWindow(origin);
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN)
            ignoreTouchStream = !GameFrame.contains(event.getX(), event.getY(), origin[0], origin[1],
                mUnityPlayer.getWidth(), mUnityPlayer.getHeight());
        if (ignoreTouchStream) {
            if (event.getActionMasked() == MotionEvent.ACTION_UP ||
                    event.getActionMasked() == MotionEvent.ACTION_CANCEL) ignoreTouchStream = false;
            return true;
        }
        if (origin[0] == 0 && origin[1] == 0) return super.onTouchEvent(event);
        // Child-dispatched events are already local. Only this Activity fallback
        // path receives window coordinates; offset all pointers/history once.
        MotionEvent local = MotionEvent.obtain(event);
        try {
            local.offsetLocation(-origin[0], -origin[1]);
            return super.onTouchEvent(local);
        } finally { local.recycle(); }
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if (viewport == null || (event.getSource() & InputDevice.SOURCE_CLASS_POINTER) == 0)
            return super.onGenericMotionEvent(event);
        mUnityPlayer.getLocationInWindow(origin);
        if (!GameFrame.contains(event.getX(), event.getY(), origin[0], origin[1],
                mUnityPlayer.getWidth(), mUnityPlayer.getHeight())) return true;
        if (origin[0] == 0 && origin[1] == 0) return super.onGenericMotionEvent(event);
        MotionEvent local = MotionEvent.obtain(event);
        try {
            local.offsetLocation(-origin[0], -origin[1]);
            return super.onGenericMotionEvent(local);
        } finally { local.recycle(); }
    }

    private static final class Viewport extends FrameLayout {
        Viewport(Context context) {
            super(context);
            setBackgroundColor(Color.BLACK);
            setClipChildren(true);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = GameFrame.width(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec));
            super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
        }
    }
}
