package com.hrirake.ninesols.installer;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;
import java.io.*;
import java.util.UUID;
import java.util.zip.ZipFile;
import java.nio.charset.StandardCharsets;
import org.json.*;

/** SAF document URIs stay URIs: never convert them to guessed filesystem paths. */
final class PlayerBackupTransfer {
    static final int EXPORT=7421,IMPORT=7422;
    private final Activity activity;
    private volatile String state="idle",message="";
    private String picker="";
    private File exportFile,candidate;
    private AlertDialog confirmation;
    private boolean closed;

    PlayerBackupTransfer(Activity activity,Bundle saved){
        this.activity=activity;
        if(saved!=null){
            picker=saved.getString("backup.picker","");
            String export=saved.getString("backup.export","");
            if(!export.isEmpty())exportFile=new File(export);
            if(!picker.isEmpty())state="picking";
        }
        if(PlayerBackupArchive.pending(activity).exists()){
            state="restart-required";message="Backup queued. Exit the game and reopen it to apply the import.";
        }
    }
    boolean busy(){return state.equals("preparing")||state.equals("picking")||
        state.equals("reading")||state.equals("writing")||state.equals("confirming");}
    boolean restartRequired(){return state.equals("restart-required");}
    String status(){
        try{return new JSONObject().put("state",state).put("message",message).toString();}
        catch(JSONException impossible){return "{\"state\":\"error\",\"message\":\"Backup status unavailable.\"}";}
    }
    void save(Bundle out){
        out.putString("backup.picker",picker);
        if(exportFile!=null)out.putString("backup.export",exportFile.getAbsolutePath());
    }
    void close(){
        closed=true;if(confirmation!=null)confirmation.dismiss();
        if(state.equals("confirming")&&candidate!=null){
            final File abandoned=candidate;
            new Thread(()->{
                try{if(abandoned.exists())PlayerBackupArchive.removeOwned(abandoned);}catch(IOException ignored){}
            },"Hrirake-import-cancel").start();
        }
    }
    private void update(String next,String text){message=text;state=next;}
    private void error(Exception error){
        update("error","Player data unchanged. "+(error.getMessage()==null?"Transfer failed.":error.getMessage()));
        if(!closed&&!activity.isFinishing())Toast.makeText(activity,message,Toast.LENGTH_LONG).show();
    }
    void exportBackup(){
        if(busy()||restartRequired()||closed)return;
        update("preparing","Preparing a player-only backup…");
        new Thread(()->{
            File prepared=null;
            try{
                prepared=File.createTempFile("hrirake-player-",".zip",activity.getCacheDir());
                final File file=prepared;
                PlayerBackupArchive.exportTo(activity,file);
                activity.runOnUiThread(()->{
                    if(closed){file.delete();return;}
                    exportFile=file;picker="export";update("picking","Choose where to save the backup.");
                    Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);intent.setType("application/zip");
                    intent.putExtra(Intent.EXTRA_TITLE,"NineSols-player-backup-"+System.currentTimeMillis()+".zip");
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    try{activity.startActivityForResult(intent,EXPORT);}
                    catch(RuntimeException e){picker="";error(e);}
                });
            }catch(Exception e){
                if(prepared!=null)prepared.delete();
                activity.runOnUiThread(()->error(e));
            }
        },"Hrirake-export-prepare").start();
    }
    void importBackup(){
        if(busy()||restartRequired()||closed)return;
        picker="import";update("picking","Choose a Hrirake player backup ZIP.");
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/zip","application/octet-stream","application/x-zip-compressed"});
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try{activity.startActivityForResult(intent,IMPORT);}
        catch(RuntimeException e){picker="";error(e);}
    }
    boolean result(int request,int result,Intent data){
        if(request!=EXPORT&&request!=IMPORT)return false;
        if(!(request==EXPORT?"export":"import").equals(picker))return true;
        picker="";
        if(result!=Activity.RESULT_OK||data==null||data.getData()==null){
            update("cancelled","Transfer cancelled. Player data unchanged.");
            if(exportFile!=null){exportFile.delete();exportFile=null;}
            return true;
        }
        Uri uri=data.getData();
        if(!"content".equals(uri.getScheme())){
            error(new IOException("Select a document through Android's file picker."));return true;
        }
        if(request==EXPORT)writeExport(uri);else readImport(uri);
        return true;
    }
    private void writeExport(Uri uri){
        update("writing","Writing and checking the exported backup…");
        final File source=exportFile;
        new Thread(()->{
            File verify=new File(activity.getCacheDir(),"backup-verify-"+UUID.randomUUID());
            try{
                PlayerBackupArchive.require(source!=null,"Export snapshot was lost. Please retry.");
                try(InputStream in=new FileInputStream(source);
                    OutputStream out=activity.getContentResolver().openOutputStream(uri,"wt")){
                    PlayerBackupArchive.require(out!=null,"Cannot write the selected document.");
                    byte[] buffer=new byte[16384];int n;
                    while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
                    out.flush();
                }
                // A successful stream open/close alone is not proof of export.
                try(InputStream in=activity.getContentResolver().openInputStream(uri)){
                    PlayerBackupArchive.require(in!=null,"Cannot verify the exported document.");
                    JSONObject received=PlayerBackupArchive.stage(in,verify);
                    // Read-back must be this snapshot, not merely some valid
                    // older archive returned by a stale/cloud provider.
                    try(ZipFile zip=new ZipFile(source);
                        InputStream expected=zip.getInputStream(zip.getEntry("manifest.json"))){
                        JSONObject original=new JSONObject(new String(PlayerBackupArchive.read(expected,64*1024),
                            StandardCharsets.UTF_8));
                        PlayerBackupArchive.require(original.toString().equals(received.toString()),
                            "The document provider returned a different backup. Export verification failed.");
                    }
                }
                activity.runOnUiThread(()->{
                    update("done","Backup exported and verified. Keep this ZIP safe; it contains your saves and controls.");
                    if(!closed)Toast.makeText(activity,message,Toast.LENGTH_LONG).show();
                });
            }catch(Exception e){activity.runOnUiThread(()->error(e));}
            finally{
                try{if(verify.exists())PlayerBackupArchive.removeOwned(verify);}catch(IOException ignored){}
                if(source!=null)source.delete();exportFile=null;
            }
        },"Hrirake-export-write").start();
    }
    private void readImport(Uri uri){
        update("reading","Validating the backup. Existing saves are not being changed.");
        candidate=new File(PlayerBackupArchive.pending(activity).getParentFile(),"candidate-"+UUID.randomUUID());
        final File staging=candidate;
        new Thread(()->{
            try(InputStream in=activity.getContentResolver().openInputStream(uri)){
                PlayerBackupArchive.require(in!=null,"Cannot read the selected document.");
                JSONObject manifest=PlayerBackupArchive.stage(in,staging);
                activity.runOnUiThread(()->confirmImport(staging,manifest));
            }catch(Exception e){
                try{if(staging.exists())PlayerBackupArchive.removeOwned(staging);}catch(IOException ignored){}
                activity.runOnUiThread(()->error(e));
            }
        },"Hrirake-import-validate").start();
    }
    private void confirmImport(File staging,JSONObject manifest){
        if(closed||activity.isFinishing()){
            // Never approve from a destroyed Activity or leave a large unused
            // candidate behind after picker/rotation interruption.
            new Thread(()->{
                try{if(staging.exists())PlayerBackupArchive.removeOwned(staging);}catch(IOException ignored){}
            },"Hrirake-import-cancel").start();
            return;
        }
        try{
            StringBuilder summary=new StringBuilder();
            for(String group:PlayerBackupArchive.groups(manifest))summary.append("\n• ").append(group);
            boolean mapping=false;JSONArray files=manifest.getJSONArray("files");
            for(int i=0;i<files.length();i++)mapping|=files.getJSONObject(i).getString("name").equals(PlayerBackupArchive.CONTROLLER);
            if(mapping)summary.append("\n• Controller/key mapping");
            update("confirming","Review which player data will be replaced.");
            confirmation=new AlertDialog.Builder(activity).setTitle("Import player backup?")
                .setMessage("Validated backup:"+summary+
                    "\n\nOnly these slots/control files will be replaced on the next fresh app launch. "+
                    "Unlisted slots and game resources stay untouched. Previous data is retained locally for recovery."+
                    "\n\nAfter confirming, exit and reopen the app. Never uninstall or clear app data.")
                .setPositiveButton("Queue import",(d,w)->{
                    try{
                        PlayerBackupArchive.queue(activity,staging);
                        update("restart-required","Backup queued. Use Exit to apply import, then reopen the app.");
                    }catch(Exception e){error(e);}
                }).setNegativeButton("Cancel",(d,w)->cancelImport(staging))
                .setOnCancelListener(d->cancelImport(staging)).create();
            confirmation.show();
        }catch(Exception e){error(e);}
    }
    private void cancelImport(File staging){
        try{if(staging.exists())PlayerBackupArchive.removeOwned(staging);}
        catch(IOException e){error(e);return;}
        update("cancelled","Import cancelled. Existing saves and controls are unchanged.");
    }
}
