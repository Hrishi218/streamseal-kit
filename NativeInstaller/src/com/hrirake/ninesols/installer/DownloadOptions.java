package com.hrirake.ninesols.installer;

/** Validated policy only: settings can never change release URLs or integrity checks. */
public final class DownloadOptions {
    public static final int AUTO=0, BOTH=0, PRIMARY=1, MIRROR=2;
    public final int connections, servers;
    public final boolean wifiOnly;
    public final boolean redownloadFiles;
    public DownloadOptions(int connections,int servers,boolean wifiOnly) {
        this(connections,servers,wifiOnly,false);
    }
    public DownloadOptions(int connections,int servers,boolean wifiOnly,boolean redownloadFiles) {
        if(connections<0||connections>8)throw new IllegalArgumentException("Choose Auto or 1–8 connections");
        if(servers<0||servers>2)throw new IllegalArgumentException("Unknown server preference");
        this.connections=connections;this.servers=servers;this.wifiOnly=wifiOnly;
        this.redownloadFiles=redownloadFiles;
    }
    public static DownloadOptions restored(int connections,int servers,boolean wifiOnly) {
        return new DownloadOptions(connections>=0&&connections<=8?connections:AUTO,
            servers>=0&&servers<=2?servers:BOTH,wifiOnly);
    }
    public static DownloadOptions restored(int connections,int servers,boolean wifiOnly,boolean redownloadFiles) {
        return new DownloadOptions(connections>=0&&connections<=8?connections:AUTO,
            servers>=0&&servers<=2?servers:BOTH,wifiOnly,redownloadFiles);
    }
    public int effectiveConnections(boolean metered) {
        return connections==AUTO?(metered?2:8):connections;
    }
    public String serverLabel(){return servers==BOTH?"Both mirrors":servers==PRIMARY?"Primary preferred":"Mirror preferred";}
    public boolean useMirror(int lane,int failures) {
        return ((servers==BOTH?lane:servers==MIRROR?1:0)+failures)%2==1;
    }
}
