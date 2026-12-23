package com.hrirake.ninesols.installer;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Default to touch; Android device enumeration is not user consent to hide it.
 * Decisions last for this game Activity/session, not saves or persistent layouts.
 */
final class TouchInputConsent implements ExternalInput.Consent {
    private final Activity activity;
    private final ExternalInput input;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final Map<String,Boolean> choices=new HashMap<>();
    private volatile Set<String> approved=Collections.emptySet();
    private volatile boolean resumed,closed;
    private AlertDialog dialog;
    private List<ExternalInput.Hardware> pending;
    private final Runnable reconcile=new Runnable(){public void run(){reconcile();}};

    TouchInputConsent(Activity activity,ExternalInput input){
        this.activity=activity;this.input=input;
        input.setDeviceListener(reconcile);
    }
    public boolean allows(ExternalInput.Hardware device){
        return !closed&&resumed&&device!=null&&approved.contains(device.key);
    }
    boolean allows(int id){return allows(input.hardware(id));}
    boolean canReconsider(){
        // Touch mode is an explicit hard gate: merely having hardware connected
        // or rapidly tapping touch buttons must never arm the recovery gesture.
        // Only the accepted external-device mode (which hides touch) may do so.
        if(approved.isEmpty()||closed||!resumed||dialog!=null||
                activity.isFinishing()||activity.isDestroyed())return false;
        for(ExternalInput.Hardware device:input.hardware())if(allows(device))return true;
        return false;
    }
    boolean reconsider(){
        if(!canReconsider())return false;
        // Restore the existing touch-first protocol before asking again. Do not
        // retain held/pulsed controller buttons across a changed answer.
        approved=Collections.emptySet();
        input.clearState();
        for(ExternalInput.Hardware device:input.hardware())choices.remove(device.key);
        handler.removeCallbacks(reconcile);handler.post(reconcile);
        return true;
    }
    void resume(){resumed=true;handler.removeCallbacks(reconcile);handler.post(reconcile);}
    void pause(){resumed=false;if(dialog!=null)dialog.dismiss();}
    void close(){
        closed=true;resumed=false;approved=Collections.emptySet();
        input.setDeviceListener(null);handler.removeCallbacks(reconcile);
        if(dialog!=null)dialog.dismiss();
    }
    private boolean connected(ExternalInput.Hardware device){
        ExternalInput.Hardware current=input.hardware(device.id);
        return current!=null&&current.key.equals(device.key);
    }
    private void choose(List<ExternalInput.Hardware> devices,boolean use){
        if(closed)return;
        for(ExternalInput.Hardware device:devices)if(connected(device))choices.put(device.key,use);
        Set<String> allowed=new HashSet<>();
        for(Map.Entry<String,Boolean> choice:choices.entrySet())if(choice.getValue())allowed.add(choice.getKey());
        approved=Collections.unmodifiableSet(allowed);
    }
    private void reconcile(){
        if(closed||!resumed||activity.isFinishing()||activity.isDestroyed())return;
        if(dialog!=null){
            for(ExternalInput.Hardware device:pending)if(!connected(device)){dialog.dismiss();return;}
            return;
        }
        final List<ExternalInput.Hardware> unknown=new ArrayList<>();
        for(ExternalInput.Hardware device:input.hardware())if(!choices.containsKey(device.key))unknown.add(device);
        if(unknown.isEmpty())return;
        StringBuilder names=new StringBuilder();
        for(int i=0;i<Math.min(unknown.size(),3);i++){
            if(i>0)names.append('\n');
            ExternalInput.Hardware device=unknown.get(i);
            names.append(device.keyboard?"Keyboard: ":"Controller: ").append(device.name);
        }
        if(unknown.size()>3)names.append("\nOther connected input devices");
        pending=unknown;
        dialog=new AlertDialog.Builder(activity).setTitle("Use keyboard / gamepad?")
            .setMessage("Android reports:\n"+names+"\n\nDid you connect these devices and want to hide the touch controls? "+
                "If not, choose No to keep touch icons visible.\n\n"+
                "While touch icons are hidden, double-tap the screen to show them and ask again. Saves and touch layouts stay unchanged.")
            .setPositiveButton("Yes, use devices",(d,w)->choose(unknown,true))
            .setNegativeButton("No, keep touch icons",(d,w)->choose(unknown,false))
            .setOnCancelListener(d->choose(unknown,false))
            .create();
        dialog.setOnDismissListener(d->{
            dialog=null;pending=null;
            if(!closed&&resumed){handler.removeCallbacks(reconcile);handler.post(reconcile);}
        });
        try{dialog.show();}
        catch(RuntimeException unavailable){
            // A missing/destroyed window must never turn into invisible controls.
            choose(unknown,false);dialog=null;pending=null;
        }
    }
}
