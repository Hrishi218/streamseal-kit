package com.hrirake.ninesols.installer;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Keep Unity's surface inside its authored landscape extent on long phones.
 * Ordinary 16:9, 16:10 and 4:3 windows keep their exact existing dimensions.
 * This changes the real surface bounds, not an overlay hiding rendered art.
 */
public final class GameActivity extends VerifiedUnityPlayerActivity {
    private Viewport viewport;
    private final int[] origin = new int[2];
    private boolean ignoreTouchStream;
    private ExternalInput externalInput;
    private boolean inputPaused, inputFocused = true;

    @Override protected void onCreate(Bundle state) {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        super.onCreate(state);
        if(mUnityPlayer==null)return; // Bootstrap owns incomplete/update installations.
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
    }

    // Called from Unity's main thread; ExternalInput synchronizes with UI events.
    public float[] externalInputSnapshot() {
        return externalInput == null ? new float[24] : externalInput.snapshot();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if(externalInput!=null && externalInput.key(event))return true;
        return super.dispatchKeyEvent(event); // Preserve physical keyboard/IME input.
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if(externalInput!=null && externalInput.motion(event))return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        inputPaused=false;
        if(externalInput!=null)externalInput.enabled(inputFocused);
    }

    @Override protected void onPause() {
        inputPaused=true;
        if(externalInput!=null)externalInput.enabled(false);
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        inputFocused=focus;
        if(externalInput!=null)externalInput.enabled(focus && !inputPaused);
        super.onWindowFocusChanged(focus);
    }

    @Override protected void onDestroy() {
        if(externalInput!=null){externalInput.close();externalInput=null;}
        super.onDestroy();
    }

    /**
     * Existing AndroidDisplayResolution asks currentActivity.findViewById(content)
     * for the real drawable window. Return the measured Unity viewport so its
     * existing aspect-preserving render-size observer never stretches a wide
     * backbuffer into a narrower surface. No C# or OBB rebuild is necessary.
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
