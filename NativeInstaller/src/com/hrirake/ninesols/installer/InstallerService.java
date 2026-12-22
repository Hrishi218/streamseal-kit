package com.hrirake.ninesols.installer;

import android.app.*;
import android.content.*;
import android.net.*;
import android.os.*;

public final class InstallerService extends Service {
    static final String CHANNEL="hrirake-installation";
    static final int ID=7319;
    final Handler handler=new Handler(Looper.getMainLooper());
    InstallerCore core; PowerManager.WakeLock lock;
    ConnectivityManager connectivity; ConnectivityManager.NetworkCallback callback;
    final Runnable notificationTick=new Runnable(){public void run(){
        if(core==null)return;
        InstallerCore.Status status=core.status;
        if(status.complete){stopForeground(true);stopSelf();return;}
        boolean hold=status.running&&!status.paused&&core.platform.online();
        if(hold&&!lock.isHeld())lock.acquire(10*60*1000L);
        else if(!hold&&lock.isHeld())lock.release();
        ((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).notify(ID,notification());
        handler.postDelayed(this,1000);
    }};
    @Override public void onCreate(){
        super.onCreate();
        if(Build.VERSION.SDK_INT>=26)((NotificationManager)getSystemService(NOTIFICATION_SERVICE))
            .createNotificationChannel(new NotificationChannel(CHANNEL,"Game installation",NotificationManager.IMPORTANCE_LOW));
        lock=((PowerManager)getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"hrirake:install");
        try {
            core=InstallerRuntime.get(this);
            connectivity=(ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE);
            callback=new ConnectivityManager.NetworkCallback(){
                @Override public void onAvailable(Network network){core.networkChanged();}
                @Override public void onLost(Network network){core.networkChanged();}
            };
            connectivity.registerNetworkCallback(new NetworkRequest.Builder().addCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),callback);
        }catch(Exception e){android.util.Log.e("HrirakeInstaller","Cannot prepare installer",e);stopSelf();}
    }
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(core==null)return START_NOT_STICKY;
        startForeground(ID,notification());
        String action=intent==null?"":intent.getAction();
        if("pause".equals(action))core.pause(true);
        if("resume".equals(action)||"retry".equals(action))core.pause(false);
        if(!core.status.running)new Thread(new Runnable(){public void run(){core.run();}},"Hrirake-installer").start();
        handler.removeCallbacks(notificationTick);handler.post(notificationTick);
        return START_STICKY;
    }
    Notification notification(){
        Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,CHANNEL):new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("Nine Sols")
            .setContentText(core==null?"Preparing installation":core.status.stage)
            .setOngoing(core!=null&&core.status.running).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this,0,new Intent(this,BootstrapActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT|(Build.VERSION.SDK_INT>=23?PendingIntent.FLAG_IMMUTABLE:0)));
        if(core!=null)b.setProgress(100,(int)(100d*core.status.verified/Math.max(1,core.status.total)),false);
        return b.build();
    }
    @Override public android.os.IBinder onBind(Intent intent){return null;}
    @Override public void onTimeout(int startId,int foregroundServiceType){
        if(core!=null)core.cancel();
        stopForeground(true);stopSelf();
    }
    @Override public void onDestroy(){
        handler.removeCallbacks(notificationTick);
        if(connectivity!=null&&callback!=null)try{connectivity.unregisterNetworkCallback(callback);}catch(Exception ignored){}
        if(lock!=null&&lock.isHeld())lock.release();
        if(core!=null&&!core.status.complete)core.cancel();
        super.onDestroy();
    }
}
