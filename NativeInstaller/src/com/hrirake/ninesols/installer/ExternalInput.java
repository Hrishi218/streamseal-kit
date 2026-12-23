package com.hrirake.ninesols.installer;

import android.content.Context;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.util.LinkedHashMap;
import java.util.Locale;

/**
 * Android's normalized controller protocol, independent of the desktop-only
 * platform filters in the recovered InControl DLL. Keyboard events still go to
 * Unity's normal keyboard bindings. No IME/service enumeration or permissions.
 */
final class ExternalInput implements InputManager.InputDeviceListener {
    interface Consent { boolean allows(Hardware device); }
    static final class Hardware {
        final int id;
        final boolean keyboard;
        final String name,key;
        Hardware(InputDevice device,boolean keyboard){
            id=device.getId();this.keyboard=keyboard;
            name=device.getName()==null?"External device":device.getName();
            // Session identity independent of Android's reconnect-assigned ID.
            // No preferences, device identifier logging or save writes.
            key=(keyboard?"keyboard:":"controller:")+device.getDescriptor()+":"+
                device.getVendorId()+":"+device.getProductId()+":"+name;
        }
    }
    // JNI snapshot v1: version, alphabetic keyboard, controller style, device id;
    // LX, LY(up positive), RX, RY, A/B/X/Y, LB/RB/LT/RT, dpad U/D/L/R,
    // start/select, L3/R3. Keep in sync with AndroidExternalInput.cs.
    static final int HEADER = 4, CONTROLS = 20;
    static final class Pad {
        final int id, style;
        final Hardware hardware;
        final float[] held = new float[CONTROLS], pressed = new float[CONTROLS];
        float hatX, hatY;
        float leftTrigger, rightTrigger;
        Pad(InputDevice d) { id=d.getId(); style=style(d.getVendorId(),d.getProductId(),d.getName());
            hardware=new Hardware(d,false); }
        void button(int index, boolean down) {
            held[index]=down?1:0;
            if(down) pressed[index]=1; // Retain taps shorter than a Unity frame.
        }
        void clear() {
            java.util.Arrays.fill(held,0);java.util.Arrays.fill(pressed,0);
            hatX=hatY=leftTrigger=rightTrigger=0;
        }
    }
    private final InputManager manager;
    private final LinkedHashMap<Integer,Pad> pads = new LinkedHashMap<>();
    private int selected=-1;
    private boolean keyboard, enabled=true;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private Hardware[] hardware=new Hardware[0];
    private String hardwareSignature="";
    private Runnable deviceListener;

    ExternalInput(Context context) {
        manager=(InputManager)context.getSystemService(Context.INPUT_SERVICE);
        if(manager!=null)manager.registerInputDeviceListener(this,handler);
        refresh();
    }
    static int style(int vendor,int product,String name) {
        String n=name==null?"":name.toLowerCase(Locale.ROOT);
        if(vendor==0x054c && (product==0x0ce6 || product==0x0df2) || n.contains("dualsense"))return 2;
        if(vendor==0x054c || n.contains("dualshock"))return 3;
        if(vendor==0x045e || n.contains("xbox") || n.contains("x-box"))return 1;
        return 4; // Generic, never label an unidentified device as DualSense.
    }
    static boolean controller(InputDevice d) {
        return d!=null && !d.isVirtual() &&
            (d.supportsSource(InputDevice.SOURCE_GAMEPAD) || d.supportsSource(InputDevice.SOURCE_JOYSTICK));
    }
    static boolean keyboard(InputDevice d) {
        return d!=null && !d.isVirtual() && !controller(d) &&
            d.supportsSource(InputDevice.SOURCE_KEYBOARD) &&
            d.getKeyboardType()==InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }
    synchronized void refresh() {
        java.util.HashSet<Integer> found=new java.util.HashSet<>();
        java.util.ArrayList<Hardware> devices=new java.util.ArrayList<>();
        keyboard=false;
        for(int id:InputDevice.getDeviceIds()) {
            InputDevice d=InputDevice.getDevice(id);
            keyboard|=keyboard(d);
            if(keyboard(d))devices.add(new Hardware(d,true));
            if(controller(d)) {
                found.add(id);
                Hardware descriptor=new Hardware(d,false);devices.add(descriptor);
                int style=style(d.getVendorId(),d.getProductId(),d.getName());
                if(!pads.containsKey(id) || pads.get(id).style!=style ||
                        !pads.get(id).hardware.key.equals(descriptor.key))pads.put(id,new Pad(d));
            }
        }
        pads.keySet().retainAll(found);
        if(!pads.containsKey(selected))selected=pads.isEmpty()?-1:pads.keySet().iterator().next();
        hardware=devices.toArray(new Hardware[0]);
        StringBuilder signature=new StringBuilder();
        for(Hardware device:hardware)signature.append(device.id).append(':').append(device.key).append('\n');
        String current=signature.toString();
        if(!current.equals(hardwareSignature)){
            hardwareSignature=current;
            if(deviceListener!=null){handler.removeCallbacks(deviceListener);handler.post(deviceListener);}
        }
    }
    synchronized Hardware[] hardware(){return hardware.clone();}
    synchronized Hardware hardware(int id){
        for(Hardware device:hardware)if(device.id==id)return device;
        return null;
    }
    synchronized void setDeviceListener(Runnable listener){
        if(deviceListener!=null)handler.removeCallbacks(deviceListener);
        deviceListener=listener;
        if(listener!=null)handler.post(listener);
    }
    synchronized void enabled(boolean value) {
        enabled=value;
        clearState();
        if(value)refresh();
    }
    synchronized void clearState() {
        for(Pad pad:pads.values())pad.clear();
    }
    void close() {
        setDeviceListener(null);
        if(manager!=null)manager.unregisterInputDeviceListener(this);
        synchronized(this){pads.clear();hardware=new Hardware[0];keyboard=false;selected=-1;}
    }
    public void onInputDeviceAdded(int id){refresh();}
    public void onInputDeviceRemoved(int id){refresh();}
    public synchronized void onInputDeviceChanged(int id){pads.remove(id);refresh();}

    private Pad pad(int id) {
        Pad p=pads.get(id);
        if(p==null){refresh();p=pads.get(id);}
        return p;
    }
    private void select(Pad pad) {
        if(selected!=pad.id && pads.containsKey(selected))
            java.util.Arrays.fill(pads.get(selected).pressed,0);
        selected=pad.id;
    }
    static int button(int key) {
        switch(key) {
        case KeyEvent.KEYCODE_BUTTON_A:return 4;
        case KeyEvent.KEYCODE_BUTTON_B:return 5;
        case KeyEvent.KEYCODE_BUTTON_X:return 6;
        case KeyEvent.KEYCODE_BUTTON_Y:return 7;
        case KeyEvent.KEYCODE_BUTTON_L1:return 8;
        case KeyEvent.KEYCODE_BUTTON_R1:return 9;
        case KeyEvent.KEYCODE_BUTTON_L2:return 10;
        case KeyEvent.KEYCODE_BUTTON_R2:return 11;
        case KeyEvent.KEYCODE_DPAD_UP:return 12;
        case KeyEvent.KEYCODE_DPAD_DOWN:return 13;
        case KeyEvent.KEYCODE_DPAD_LEFT:return 14;
        case KeyEvent.KEYCODE_DPAD_RIGHT:return 15;
        case KeyEvent.KEYCODE_BUTTON_START:return 16;
        case KeyEvent.KEYCODE_BUTTON_SELECT:
        case KeyEvent.KEYCODE_BACK:return 17;
        case KeyEvent.KEYCODE_BUTTON_THUMBL:return 18;
        case KeyEvent.KEYCODE_BUTTON_THUMBR:return 19;
        default:return -1;
        }
    }
    synchronized boolean key(KeyEvent event) {
        Pad p=pad(event.getDeviceId());
        int index=button(event.getKeyCode());
        if(p==null || index<0)return false;
        if(enabled && (event.getAction()==KeyEvent.ACTION_DOWN || event.getAction()==KeyEvent.ACTION_UP)) {
            p.button(index,event.getAction()==KeyEvent.ACTION_DOWN && !event.isCanceled());
            if(event.getAction()==KeyEvent.ACTION_DOWN && !event.isCanceled())select(p);
        }
        return true;
    }
    static float axis(MotionEvent e,int axis,int fallback) {
        InputDevice d=InputDevice.getDevice(e.getDeviceId());
        InputDevice.MotionRange range=d==null?null:d.getMotionRange(axis,e.getSource());
        // Some devices report motion ranges under a combined source mask.
        if(range==null && d!=null)range=d.getMotionRange(axis);
        if(range==null)return fallback<0?0:axis(e,fallback,-1);
        float value=e.getAxisValue(axis);
        return Math.abs(value)<=Math.max(.12f,range.getFlat())?0:Math.max(-1,Math.min(1,value));
    }
    static float axis(MotionEvent e,int axis) { return axis(e,axis,-1); }
    synchronized boolean motion(MotionEvent e) {
        int source=e.getSource();
        if((source & (InputDevice.SOURCE_JOYSTICK | InputDevice.SOURCE_GAMEPAD))==0)return false;
        Pad p=pad(e.getDeviceId());
        if(p==null)return false;
        if(enabled && e.getActionMasked()==MotionEvent.ACTION_MOVE) {
            p.held[0]=axis(e,MotionEvent.AXIS_X);p.held[1]=-axis(e,MotionEvent.AXIS_Y);
            // Standard pads use Z/RZ for the right stick; some report RX/RY only.
            p.held[2]=axis(e,MotionEvent.AXIS_Z,MotionEvent.AXIS_RX);
            p.held[3]=-axis(e,MotionEvent.AXIS_RZ,MotionEvent.AXIS_RY);
            p.leftTrigger=Math.max(0,Math.max(axis(e,MotionEvent.AXIS_LTRIGGER),axis(e,MotionEvent.AXIS_BRAKE)));
            p.rightTrigger=Math.max(0,Math.max(axis(e,MotionEvent.AXIS_RTRIGGER),axis(e,MotionEvent.AXIS_GAS)));
            p.hatX=axis(e,MotionEvent.AXIS_HAT_X);p.hatY=axis(e,MotionEvent.AXIS_HAT_Y);
            boolean active=false;
            for(int i=0;i<4;i++)active|=p.held[i]!=0;
            if(active || p.leftTrigger>0 || p.rightTrigger>0 || p.hatX!=0 || p.hatY!=0)select(p);
        }
        return true;
    }
    synchronized float[] snapshot() {
        return snapshot(null);
    }
    synchronized float[] snapshot(Consent consent) {
        float[] result=new float[HEADER+CONTROLS];
        result[0]=1;
        if(!enabled)return result;
        if(consent==null)result[1]=keyboard?1:0;
        else for(Hardware device:hardware)if(device.keyboard&&consent.allows(device)){result[1]=1;break;}
        Pad p=pads.get(selected);
        if(p==null)return result;
        if(consent!=null&&!consent.allows(p.hardware)){
            p.clear(); // Never replay pre-confirmation presses after approval.
            return result;
        }
        result[2]=p.style;result[3]=p.id;
        for(int i=0;i<CONTROLS;i++)result[HEADER+i]=Math.max(p.held[i],p.pressed[i]);
        // Signed stick axes must not be clamped by the zero-valued pulse latch.
        for(int i=0;i<4;i++)result[HEADER+i]=p.held[i];
        result[HEADER+10]=Math.max(result[HEADER+10],p.leftTrigger);
        result[HEADER+11]=Math.max(result[HEADER+11],p.rightTrigger);
        result[HEADER+12]=Math.max(result[HEADER+12],Math.max(0,-p.hatY));
        result[HEADER+13]=Math.max(result[HEADER+13],Math.max(0,p.hatY));
        result[HEADER+14]=Math.max(result[HEADER+14],Math.max(0,-p.hatX));
        result[HEADER+15]=Math.max(result[HEADER+15],Math.max(0,p.hatX));
        java.util.Arrays.fill(p.pressed,0);
        return result;
    }
}
