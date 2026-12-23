package com.hrirake.ninesols.installer;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;

/** Settings persistence shared by UI/runtime; invalid stored types fail to safe defaults. */
final class InstallerPreferences {
    static SharedPreferences preferences(Context c){return c.getSharedPreferences("hrirake-installer",0);}
    static DownloadOptions load(Context c){
        SharedPreferences p=preferences(c);
        try{return DownloadOptions.restored(p.getInt("connections",0),p.getInt("servers",0),p.getBoolean("wifi-only",false),
            p.getBoolean("redownload-explicit",false));}
        catch(ClassCastException e){return DownloadOptions.restored(0,0,false,false);}
    }
    static void save(Context c,DownloadOptions o)throws IOException {
        if(!preferences(c).edit().putInt("connections",o.connections).putInt("servers",o.servers)
            .putBoolean("wifi-only",o.wifiOnly).putBoolean("redownload-explicit",o.redownloadFiles)
            .commit())throw new IOException("Could not save download settings");
    }
}
