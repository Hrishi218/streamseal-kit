package com.hrirake.ninesols.installer;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.Locale;

/** Native, pre-Unity installer; it needs neither OBB nor audio to open. */
public final class BootstrapActivity extends Activity {
    static final int INK=Color.rgb(6,13,19),PANEL=Color.rgb(10,21,27),GOLD=Color.rgb(209,184,117),
        IVORY=Color.rgb(240,232,207),MUTED=Color.rgb(145,166,166);
    InstallerCore core; TextView stage,amount,speed,eta,percentage,error,server;
    ProgressBar progress; Button pause,retry,settingsButton,exportButton,startUpdate;
    boolean resumed,launched,settingsOpen,updateApproved;
    PlayerBackupTransfer playerBackup;
    final Handler handler=new Handler(Looper.getMainLooper());
    long previousBytes,previousTime; double smoothedSpeed;
    Typeface face;
    final Runnable tick=new Runnable(){public void run(){
        if(core==null)return;
        if(playerBackup!=null&&(playerBackup.busy()||playerBackup.restartRequired())){
            stage.setText(playerBackup.status().contains("restart-required")?"Close and reopen to import":"Player backup transfer");
            handler.postDelayed(this,500);return;
        }
        if(!updateApproved&&!core.status.complete){
            stage.setText("Ready to update — export your saves and controls first");
            handler.postDelayed(this,500);return;
        }
        InstallerCore.Status s=core.status;
        if(s.complete){if(resumed&&!settingsOpen)launchGame();else handler.postDelayed(this,500);return;}
        stage.setText(s.stage);error.setText(s.error);error.setVisibility(s.error.length()==0?View.GONE:View.VISIBLE);
        long now=System.currentTimeMillis();long bytes=s.network;
        if(previousTime>0&&now>previousTime){
            double measured=Math.max(0,bytes-previousBytes)*1000d/(now-previousTime);
            smoothedSpeed=smoothedSpeed==0?measured:smoothedSpeed*.75+measured*.25;
        }
        previousBytes=bytes;previousTime=now;
        double fraction=(double)s.verified/Math.max(1,s.total);
        progress.setProgress((int)(fraction*10000));
        percentage.setText(String.format(Locale.US,"%.1f%%",fraction*100));
        amount.setText(InstallerCore.format(s.verified)+" / "+InstallerCore.format(s.total));
        speed.setText(s.paused?"Paused":String.format(Locale.US,"%.1f MB/s",smoothedSpeed/1000000));
        long remaining=smoothedSpeed>1?(long)((s.total-s.verified)/smoothedSpeed):-1;
        eta.setText(remaining<0?"Estimating time remaining":remaining<60?"Less than a minute remaining":
            String.format(Locale.US,"%d min remaining",remaining/60));
        server.setText(InstallerRuntime.options(BootstrapActivity.this).serverLabel()+"  ·  up to "+
            core.platform.connections()+" connections  ·  "+core.version);
        pause.setText(s.paused?"Resume":"Pause");
        retry.setVisibility(s.error.length()>0?View.VISIBLE:View.GONE);
        handler.postDelayed(this,500);
    }};
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);getWindow().setFlags(1024,1024);
        updateApproved=saved!=null&&saved.getBoolean("backup.updateApproved",false);
        playerBackup=new PlayerBackupTransfer(this,saved);
        getWindow().getDecorView().setSystemUiVisibility(5894);
        getWindow().setBackgroundDrawable(new ColorDrawable(INK));
        new Thread(new Runnable(){public void run(){
            try {
                PlayerBackupArchive.applyPending(BootstrapActivity.this);
                core=InstallerRuntime.get(BootstrapActivity.this);
                final boolean valid=core.lightweightValid();
                runOnUiThread(new Runnable(){public void run(){
                    if(isFinishing()||isDestroyed())return;
                    if(playerBackup.restartRequired()&&!PlayerBackupArchive.pending(BootstrapActivity.this).exists()){
                        playerBackup.close();playerBackup=new PlayerBackupTransfer(BootstrapActivity.this,null);
                    }
                    if(valid&&!playerBackup.busy()&&!playerBackup.restartRequired()){launchGame();return;}
                    buildScreen();
                    if(Build.VERSION.SDK_INT>=33&&checkSelfPermission("android.permission.POST_NOTIFICATIONS")!=0)
                        requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},7319);
                    if(updateApproved)command(null);
                }});
            }catch(final Exception e){runOnUiThread(new Runnable(){public void run(){showFatal(e.getMessage());}});}
        }},"Hrirake-local-check").start();
    }
    int dp(float value){return (int)(value*getResources().getDisplayMetrics().density+.5f);}
    TextView text(String value,int sp,int color){
        TextView v=new TextView(this);v.setText(value);v.setTextSize(sp);v.setTextColor(color);
        if(face!=null)v.setTypeface(face);return v;
    }
    LinearLayout row(){LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.HORIZONTAL);return v;}
    GradientDrawable background(int color,boolean border){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(3));
        if(border)d.setStroke(dp(1),Color.argb(180,145,132,88));return d;
    }
    void space(LinearLayout parent,int height){View v=new View(this);parent.addView(v,new LinearLayout.LayoutParams(1,dp(height)));}
    void line(LinearLayout parent){View v=new View(this);v.setBackgroundColor(Color.argb(160,130,121,81));
        parent.addView(v,new LinearLayout.LayoutParams(-1,dp(1)));}
    void buildScreen(){
        try{face=Typeface.createFromAsset(getAssets(),"installer/Interface.ttf");}catch(Exception ignored){}
        FrameLayout root=new FrameLayout(this);root.setBackgroundColor(INK);
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setClipToPadding(false);
        LinearLayout frame=new LinearLayout(this);frame.setOrientation(LinearLayout.VERTICAL);
        frame.setPadding(dp(32),dp(20),dp(32),dp(20));frame.setBackground(background(PANEL,true));
        int available=getResources().getDisplayMetrics().widthPixels;
        FrameLayout.LayoutParams panel=new FrameLayout.LayoutParams(Math.min(dp(780),available-dp(48)),-2,Gravity.CENTER);
        LinearLayout shell=new LinearLayout(this);shell.setOrientation(LinearLayout.VERTICAL);shell.setGravity(Gravity.CENTER);
        shell.setPadding(dp(24),dp(20),dp(24),dp(20));
        shell.addView(frame,new LinearLayout.LayoutParams(Math.min(dp(780),available-dp(48)),-2));
        scroll.addView(shell,new ScrollView.LayoutParams(-1,-1));root.addView(scroll,new FrameLayout.LayoutParams(-1,-1));
        TextView title=text("NINE SOLS",32,IVORY);if(Build.VERSION.SDK_INT>=21)title.setLetterSpacing(.16f);
        LinearLayout heading=row();heading.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        settingsButton=button("\u2699",false);settingsButton.setContentDescription("Download settings");
        settingsButton.setOnClickListener(v->showDownloadSettings());
        heading.addView(settingsButton,new LinearLayout.LayoutParams(dp(52),dp(48)));
        frame.addView(heading);space(frame,6);
        TextView edition=text("ANDROID PORT  /  HRIRAKE",11,GOLD);edition.setLetterSpacing(.12f);frame.addView(edition);
        space(frame,18);line(frame);space(frame,18);
        stage=text("Preparing your world",18,IVORY);frame.addView(stage);space(frame,8);
        server=text("Secure, verified game data",11,MUTED);frame.addView(server);space(frame,14);
        LinearLayout numbers=row();amount=text("0.00 GB / 6.52 GB",14,IVORY);percentage=text("0.0%",14,GOLD);
        numbers.addView(amount,new LinearLayout.LayoutParams(0,-2,1));numbers.addView(percentage);frame.addView(numbers);
        space(frame,8);progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(10000);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(GOLD));
        progress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(49,58,56)));
        frame.addView(progress,new LinearLayout.LayoutParams(-1,dp(10)));space(frame,10);
        LinearLayout timing=row();speed=text("Connecting",12,MUTED);eta=text("Estimating time remaining",12,MUTED);
        timing.addView(speed,new LinearLayout.LayoutParams(0,-2,1));timing.addView(eta);frame.addView(timing);
        space(frame,10);error=text("",13,Color.rgb(235,166,131));frame.addView(error);space(frame,14);
        LinearLayout actions=row();pause=button("Pause",false);retry=button("Retry",true);
        pause.setOnClickListener(new View.OnClickListener(){public void onClick(View v){command(core.status.paused?"resume":"pause");}});
        retry.setOnClickListener(new View.OnClickListener(){public void onClick(View v){command("retry");}});
        LinearLayout.LayoutParams buttonSize=new LinearLayout.LayoutParams(dp(150),dp(46));buttonSize.setMargins(0,0,dp(12),0);
        actions.addView(pause,buttonSize);actions.addView(retry,new LinearLayout.LayoutParams(dp(150),dp(46)));
        retry.setVisibility(View.GONE);frame.addView(actions);space(frame,14);line(frame);space(frame,10);
        LinearLayout backupActions=row();
        exportButton=button("Export saves + controls",false);
        exportButton.setOnClickListener(v->playerBackup.exportBackup());
        backupActions.addView(exportButton,new LinearLayout.LayoutParams(0,dp(52),1));
        startUpdate=button("Start update",true);
        pause.setEnabled(updateApproved);
        startUpdate.setVisibility(updateApproved?View.GONE:View.VISIBLE);
        startUpdate.setOnClickListener(v->{
            if(playerBackup.busy()||playerBackup.restartRequired())return;
            updateApproved=true;pause.setEnabled(true);startUpdate.setVisibility(View.GONE);command(null);
        });
        backupActions.addView(startUpdate,new LinearLayout.LayoutParams(0,dp(52),1));
        frame.addView(backupActions);space(frame,8);
        frame.addView(text("Downloads resume automatically. Your saves stay untouched.",11,MUTED));
        setContentView(root);handler.removeCallbacks(tick);handler.post(tick);
    }
    Button button(String name,boolean primary){
        Button b=new Button(this);b.setText(name);b.setAllCaps(false);b.setTextSize(15);b.setTextColor(primary?INK:IVORY);
        b.setBackground(background(primary?GOLD:INK,true));if(face!=null)b.setTypeface(face);return b;
    }
    void showDownloadSettings(){
        if(settingsOpen)return;
        settingsOpen=true;
        DownloadOptions current=InstallerRuntime.options(this);
        LinearLayout form=new LinearLayout(this);form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24),dp(8),dp(24),dp(8));
        TextView help=text("Changes apply immediately and preserve verified progress. More connections may not improve every network.",13,MUTED);
        form.addView(help);space(form,12);
        form.addView(text("Connections",14,IVORY));
        Spinner connections=new Spinner(this);
        connections.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,
            new String[]{"Auto (8 Wi-Fi / 2 metered)","1","2","3","4","5","6","7","8"}));
        connections.setSelection(current.connections);form.addView(connections);
        form.addView(text("Servers",14,IVORY));
        Spinner servers=new Spinner(this);
        servers.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,
            new String[]{"Both simultaneously (recommended)","Primary preferred","Mirror preferred"}));
        servers.setSelection(current.servers);form.addView(servers);
        CheckBox wifi=new CheckBox(this);wifi.setText("Download on Wi-Fi only");wifi.setTextColor(IVORY);
        wifi.setChecked(current.wifiOnly);form.addView(wifi);
        CheckBox fresh=new CheckBox(this);fresh.setText("Redownload game files once for nsv1.3 (recommended)");
        fresh.setTextColor(IVORY);fresh.setChecked(current.redownloadFiles);form.addView(fresh);
        form.addView(text("Saves are never deleted. Old resources stay until replacements are verified. "+
            "This choice applies on the next installation/retry; verified new downloads resume.",11,MUTED));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Download settings").setView(form)
            .setNegativeButton("Cancel",null).setNeutralButton("Defaults",null).setPositiveButton("Apply",null).create();
        dialog.setOnDismissListener(d->{settingsOpen=false;handler.removeCallbacks(tick);handler.post(tick);});
        dialog.setOnShowListener(d->{
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->{
                connections.setSelection(0);servers.setSelection(0);wifi.setChecked(false);fresh.setChecked(true);
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                try{
                    InstallerRuntime.applyOptions(this,new DownloadOptions(connections.getSelectedItemPosition(),
                        servers.getSelectedItemPosition(),wifi.isChecked(),fresh.isChecked()));
                    dialog.dismiss();
                }catch(Exception e){Toast.makeText(this,e.getMessage(),Toast.LENGTH_LONG).show();}
            });
        });
        dialog.show();
    }
    void command(String action){
        if(!updateApproved||playerBackup.busy()||playerBackup.restartRequired())return;
        Intent service=new Intent(this,InstallerService.class);if(action!=null)service.setAction(action);
        if(Build.VERSION.SDK_INT>=26)startForegroundService(service);else startService(service);
        handler.removeCallbacks(tick);handler.post(tick);
    }
    void launchGame(){
        if(playerBackup!=null&&(playerBackup.busy()||playerBackup.restartRequired()))return;
        if(launched)return;launched=true;
        if(!core.lightweightValid()){launched=false;buildScreen();if(updateApproved)command("retry");return;}
        if(ReleaseConfig.TEST_FIXTURE) {
            TextView result=text("NINE SOLS\n\nTest fixture installation verified.\n\n"+
                "All checksums passed. This isolated test does not launch Unity.",22,IVORY);
            result.setPadding(dp(40),dp(40),dp(40),dp(40));result.setBackgroundColor(INK);
            setContentView(result);return;
        }
        Intent game=new Intent();game.setClassName(this,"com.hrirake.ninesols.installer.GameActivity");
        game.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(game);finish();
    }
    void showFatal(String message){
        LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setPadding(dp(40),dp(40),dp(40),dp(40));
        root.setBackgroundColor(INK);root.addView(text("NINE SOLS",30,GOLD));
        root.addView(text("Installer could not start\n\n"+message,16,IVORY));setContentView(root);
        if(PlayerBackupArchive.needsRestore(this)&&!PlayerBackupArchive.unityStarted){
            Button cancel=button("Cancel queued import / recover previous data",false);
            cancel.setOnClickListener(v->{
                cancel.setEnabled(false);
                new Thread(()->{
                    try{
                        PlayerBackupArchive.discardPending(this);
                        runOnUiThread(()->recreate());
                    }catch(Exception e){runOnUiThread(()->showFatal(e.getMessage()));}
                },"Hrirake-restore-cancel").start();
            });
            root.addView(cancel);
        }
        Button exit=button("Exit",false);exit.setOnClickListener(v->finishAndRemoveTask());root.addView(exit);
    }
    @Override public void onResume(){super.onResume();resumed=true;if(core!=null&&stage!=null)handler.post(tick);}
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);setIntent(intent);launched=false;
        if(core!=null){buildScreen();if(updateApproved)command("retry");}
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        if(playerBackup!=null&&playerBackup.result(request,result,data))return;
        super.onActivityResult(request,result,data);
    }
    @Override protected void onSaveInstanceState(Bundle out){
        out.putBoolean("backup.updateApproved",updateApproved);
        if(playerBackup!=null)playerBackup.save(out);
        super.onSaveInstanceState(out);
    }
    @Override public void onPause(){resumed=false;handler.removeCallbacks(tick);super.onPause();}
    @Override public void onDestroy(){
        if(playerBackup!=null)playerBackup.close();
        handler.removeCallbacks(tick);super.onDestroy();
    }
}
