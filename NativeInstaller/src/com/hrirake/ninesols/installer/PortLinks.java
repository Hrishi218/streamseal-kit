package com.hrirake.ninesols.installer;

import android.content.Context;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Plain APK asset, independently patchable/re-signable without rebuilding Unity. */
final class PortLinks {
    static final String DEFAULT="https://discord.gg/C4sDTm5Ps3";
    static final String CHATS="https://t.me/unisolchat", BUGS="https://t.me/unisolbugs";
    static boolean valid(String url){
        return url!=null&&url.matches("https://discord\\.gg/[A-Za-z0-9_-]{2,100}");
    }
    static String parse(String text)throws Exception{
        JSONObject json=new JSONObject(text);
        if(json.getInt("version")!=1||!valid(json.getString("discordInvite")))
            throw new IllegalArgumentException("Invalid port invite configuration.");
        return json.getString("discordInvite");
    }
    static String discord(Context context){
        try(InputStream stream=context.getAssets().open("port-links.json")){
            return parse(new String(PlayerBackupArchive.read(stream,4096),StandardCharsets.UTF_8));
        }catch(Exception unavailable){return DEFAULT;}
    }
    static boolean validTelegram(String url){
        return url!=null&&url.matches("https://t\\.me/[A-Za-z][A-Za-z0-9_]{4,31}");
    }
    static String telegram(Context context,boolean bugs){
        try(InputStream stream=context.getAssets().open("port-links.json")){
            JSONObject json=new JSONObject(new String(PlayerBackupArchive.read(stream,4096),StandardCharsets.UTF_8));
            if(json.getInt("version")!=1)throw new IllegalArgumentException("Unsupported links version.");
            String url=json.getString(bugs?"telegramBugReports":"telegramChats");
            if(!validTelegram(url))throw new IllegalArgumentException("Invalid Telegram URL.");
            return url;
        }catch(Exception unavailable){return bugs?BUGS:CHATS;}
    }
}
