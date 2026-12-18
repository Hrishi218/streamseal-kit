package com.hrirake.ninesols.installer;

import android.content.*;
import android.net.*;
import java.io.*;
import org.json.JSONObject;

final class InstallerRuntime {
    private static InstallerCore instance;
    static DownloadOptions options(Context context) {
        return InstallerPreferences.load(context);
    }
    static void applyOptions(Context context,DownloadOptions value) throws IOException {
        InstallerPreferences.save(context,value);
        synchronized(InstallerRuntime.class){if(instance!=null)instance.optionsChanged();}
    }
    static synchronized InstallerCore get(Context supplied) throws Exception {
        if(instance!=null)return instance;
        final Context context=supplied.getApplicationContext();
        String manifest=new String(asset(context,"installer/manifest.json"),"UTF-8");
        JSONObject metadata=new JSONObject(manifest);
        if(!metadata.getString("package").equals(context.getPackageName()))
            throw new IOException("This data release belongs to a different Android package");
        android.content.pm.PackageInfo info=context.getPackageManager().getPackageInfo(context.getPackageName(),0);
        if(info.versionCode!=metadata.getInt("versionCode"))
            throw new IOException("APK/resource version code mismatch; install the matching APK");
        String guid=new String(asset(context,"unity_obb_guid"),"UTF-8").trim();
        if(!metadata.getString("unityGuid").trim().equals(guid))
            throw new IOException("APK/data Unity build GUID mismatch");
        final android.content.SharedPreferences settings=context.getSharedPreferences("hrirake-installer",0);
        final File appFiles=context.getExternalFilesDir(null),obb=context.getObbDir();
        if(appFiles==null||obb==null)throw new IOException("External app storage is unavailable");
        final File audio=new File(appFiles,"Audio/GeneratedSoundBanks/Android");
        final File state=new File(appFiles,"Installer");
        // APK replacement kills the process, but external receipts survive. Bind
        // them to the installed APK generation as well as the resource manifest.
        final String identity=info.versionCode+":"+info.lastUpdateTime+":"+metadata.getString("version");
        instance=new InstallerCore(manifest,asset(context,"installer/release-key.bin"),new InstallerCore.Platform(){
            public File obbDirectory(){return obb;}
            public File audioDirectory(){return audio;}
            public File stateDirectory(){return state;}
            public boolean online(){
                ConnectivityManager manager=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkInfo network=manager==null?null:manager.getActiveNetworkInfo();
                return network!=null&&network.isConnected()&&
                    (!options(context).wifiOnly || network.getType()==ConnectivityManager.TYPE_WIFI);
            }
            public int connections(){
                ConnectivityManager manager=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
                return options(context).effectiveConnections(manager==null||manager.isActiveNetworkMetered());
            }
            public DownloadOptions downloadOptions(){return options(context);}
            public String installationIdentity(){return identity;}
            public boolean requireFreshDownload(){return metadata.optString("version").equals("nsv1.3")&&
                options(context).redownloadFiles;}
            public String offlineReason(){return options(context).wifiOnly?
                "Waiting for Wi-Fi — change Download settings to allow mobile data":
                "Network interrupted — waiting for reconnection";}
            public boolean allowHttpForTests(){return ReleaseConfig.TEST_BUILD;}
            public boolean wasPaused(){return settings.getBoolean("manual-pause",false);}
            public void savePaused(boolean paused){settings.edit().putBoolean("manual-pause",paused).commit();}
            public void changed(){}
        });
        return instance;
    }
    static byte[] asset(Context context,String name)throws IOException {
        try(InputStream input=context.getAssets().open(name);ByteArrayOutputStream bytes=new ByteArrayOutputStream()){
            byte[] buffer=new byte[65536];int n;while((n=input.read(buffer))!=-1)bytes.write(buffer,0,n);
            return bytes.toByteArray();
        }
    }
}
