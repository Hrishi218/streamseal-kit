package com.hrirake.ninesols.installer;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;
import org.json.*;

/**
 * Player data only. Never archives resources, APKs, receipts or all preferences.
 * Imports are staged privately, then installed before Unity exists in a fresh
 * process. The on-disk journal recovers interrupted replacements on next launch.
 */
final class PlayerBackupArchive {
    static final String FORMAT="hrirake-player-backup";
    static final String CONTROLLER="controller-mapping.json";
    static final String[] MAPPING_KEYS={"PLAYER_PREF_BINDING","PLAYER_PREF_BINDING_VERSION","OverrideDeviceStyle"};
    static final int MAX_FILES=128, MAX_FILE=16*1024*1024, MAX_CONTROLS=256*1024;
    static final long MAX_TOTAL=128L*1024*1024;
    // A managed player may still hold old PlayerPrefs in this process. Never
    // install files or native preferences until a genuinely fresh startup.
    static volatile boolean unityStarted;

    static File root(Context c)throws IOException {
        File root=c.getExternalFilesDir(null);
        if(root==null)throw new IOException("App save storage is unavailable.");
        return root.getCanonicalFile();
    }
    static File pending(Context c){return new File(c.getFilesDir(),"player-backup/pending");}
    static boolean needsRestore(Context c){
        try{return pending(c).exists()||new File(root(c),".hrirake-restore/current/journal.json").exists();}
        catch(IOException e){return true;}
    }
    static boolean allowed(String name){
        if(name.equals(CONTROLLER)||name.equals("TouchControls/layouts.json")||
                name.equals("TouchControls/layouts.json.bak"))return true;
        return name.matches("saveslot[0-4](_BeforeNoReturnPoint)?/"+
            "(flags\\.sav(\\.bak|\\.sav\\.bak(\\.sav\\.bak)?)?|flags(_backup)?\\.txt|meta(_backup(_backup)?)?\\.txt)");
    }
    static void require(boolean value,String message)throws IOException {if(!value)throw new IOException(message);}
    static File child(File root,String relative)throws IOException {
        require(relative.indexOf('\\')<0&&!relative.startsWith("/")&&!relative.contains(".."),
            "Unsafe backup path.");
        File result=new File(root,relative);
        require(result.getCanonicalPath().equals(root.getCanonicalPath()+"/"+relative),"Linked or unsafe backup path.");
        return result;
    }
    static byte[] read(InputStream in,long limit)throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] buffer=new byte[16384];long total=0;int n;
        while((n=in.read(buffer))!=-1){
            total+=n;require(total<=limit,"Backup data exceeds the size limit.");out.write(buffer,0,n);
        }
        return out.toByteArray();
    }
    static byte[] bytes(File file,long limit)throws IOException {
        require(!Files.isSymbolicLink(file.toPath())&&file.isFile(),"Backup source is not a regular file.");
        try(InputStream in=new FileInputStream(file)){return read(in,limit);}
    }
    static void write(File file,byte[] data)throws IOException {
        require(file.getParentFile().isDirectory()||file.getParentFile().mkdirs(),"Cannot create backup directory.");
        try(FileOutputStream out=new FileOutputStream(file)){out.write(data);out.getFD().sync();}
    }
    static String hash(byte[] data)throws Exception {
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(data);StringBuilder out=new StringBuilder();
        for(byte b:digest)out.append(String.format(Locale.ROOT,"%02x",b&255));return out.toString();
    }
    static JSONObject mapping(Context c)throws JSONException {
        JSONObject result=new JSONObject();
        Map<String,?> all=preferences(c).getAll();
        for(String key:MAPPING_KEYS)if(all.containsKey(key)){
            Object value=all.get(key);
            if(value instanceof String||value instanceof Integer)result.put(key,value);
            else throw new JSONException("Unexpected controller preference type.");
        }
        return result;
    }
    // Unity's documented Android PlayerPrefs store (not UnityPlayer's class name).
    static SharedPreferences preferences(Context c){
        return c.getSharedPreferences(c.getPackageName()+".v2.playerprefs",0);
    }
    static void setMapping(Context c,JSONObject keys)throws Exception {
        validateMapping(keys);
        SharedPreferences.Editor edit=preferences(c).edit();
        for(String key:MAPPING_KEYS){
            edit.remove(key);
            if(!keys.has(key))continue;
            if(key.equals("OverrideDeviceStyle"))edit.putInt(key,keys.getInt(key));
            else edit.putString(key,keys.getString(key));
        }
        require(edit.commit(),"Controller mapping could not be saved.");
    }
    static void validateMapping(JSONObject keys)throws Exception {
        Set<String> allowed=new HashSet<>(Arrays.asList(MAPPING_KEYS));
        for(Iterator<String> it=keys.keys();it.hasNext();){
            String key=it.next();require(allowed.contains(key),"Unsupported controller preference.");
            Object value=keys.get(key);
            if(key.equals("OverrideDeviceStyle")){
                // InControl.dll InputDeviceStyle: Unknown=0 ... Thrustmaster=26.
                require(value instanceof Integer&&((Integer)value)>=0&&((Integer)value)<=26,
                    "Invalid controller icon style.");
            }else{
                require(value instanceof String&&((String)value).length()<=MAX_CONTROLS,"Invalid mapping value.");
                if(key.equals("PLAYER_PREF_BINDING")&&!((String)value).isEmpty())
                    PlayerBackupControls.validateBindings((String)value);
            }
        }
    }
    static void validatePayload(String name,byte[] data)throws Exception {
        require(allowed(name),"Unsupported file in backup: "+name);
        require(data.length>0,"Empty player data: "+name);
        if(name.equals(CONTROLLER)){
            require(data.length<=MAX_CONTROLS,"Controller mapping too large.");
            validateMapping(new JSONObject(new String(data,StandardCharsets.UTF_8)));
        }else if(name.startsWith("TouchControls/")){
            require(data.length<=MAX_CONTROLS,"Touch layout too large.");
            PlayerBackupControls.validateLayouts(new JSONObject(new String(data,StandardCharsets.UTF_8)));
        }else if(name.contains(".sav")){
            // GzipCompression.cs is misleadingly named: the actual game codec
            // is .NET DeflateStream (raw DEFLATE), NOT a gzip container.
            // Validate completion/expansion without interpreting progression.
            Inflater inflater=new Inflater(true);
            try{
                inflater.setInput(data);byte[] buffer=new byte[16384];long inflated=0;
                while(!inflater.finished()){
                    int n=inflater.inflate(buffer);inflated+=n;
                    require(inflated<=32L*1024*1024,"Inflated save exceeds the limit.");
                    require(n>0||inflater.finished(),"Truncated or invalid DEFLATE save.");
                }
                require(inflated>0&&inflater.getRemaining()==0,"Empty or trailing save data.");
            }finally{inflater.end();}
        }
        // Legacy flags/meta .txt files are opaque game-serialized data, not
        // necessarily plaintext JSON. Preserve bytes; do not decrypt/rewrite.
    }
    static void exportTo(Context context,File output)throws Exception {
        require(!unityStarted,"Close the game completely and reopen it before exporting from the installer.");
        File root=root(context);TreeMap<String,byte[]> files=new TreeMap<>();
        for(int i=0;i<5;i++)for(String suffix:new String[]{"","_BeforeNoReturnPoint"}){
            String slot="saveslot"+i+suffix;File dir=child(root,slot);
            if(!dir.exists())continue;
            require(dir.isDirectory(),"Invalid save slot.");
            File[] children=dir.listFiles();require(children!=null,"Save slot could not be read.");
            for(File file:children)if(allowed(slot+"/"+file.getName()))
                files.put(slot+"/"+file.getName(),bytes(child(root,slot+"/"+file.getName()),MAX_FILE));
        }
        for(String name:new String[]{"TouchControls/layouts.json","TouchControls/layouts.json.bak"}){
            File file=child(root,name);if(file.exists())files.put(name,bytes(file,MAX_CONTROLS));
        }
        files.put(CONTROLLER,mapping(context).toString().getBytes(StandardCharsets.UTF_8));
        require(files.size()<=MAX_FILES,"Too many player files.");
        long total=0;JSONArray entries=new JSONArray();
        for(Map.Entry<String,byte[]> item:files.entrySet()){
            validatePayload(item.getKey(),item.getValue());total+=item.getValue().length;
            require(total<=MAX_TOTAL,"Player backup too large.");
            entries.put(new JSONObject().put("name",item.getKey()).put("size",item.getValue().length)
                .put("sha256",hash(item.getValue())));
        }
        JSONObject manifest=new JSONObject().put("format",FORMAT).put("version",1)
            .put("createdUtc",new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'",Locale.ROOT){{
                setTimeZone(TimeZone.getTimeZone("UTC"));
            }}.format(new Date())).put("files",entries);
        try(FileOutputStream file=new FileOutputStream(output);ZipOutputStream zip=new ZipOutputStream(file)){
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifest.toString().getBytes(StandardCharsets.UTF_8));zip.closeEntry();
            for(Map.Entry<String,byte[]> item:files.entrySet()){
                zip.putNextEntry(new ZipEntry(item.getKey()));zip.write(item.getValue());zip.closeEntry();
            }
            zip.finish();file.getFD().sync();
        }
    }
    static JSONObject stage(InputStream source,File destination)throws Exception {
        require(!destination.exists(),"Import staging path already exists.");
        require(destination.mkdirs(),"Cannot create import staging directory.");
        Set<String> seen=new HashSet<>();JSONObject manifest=null;long total=0;
        try(ZipInputStream zip=new ZipInputStream(source)){
            ZipEntry entry;
            while((entry=zip.getNextEntry())!=null){
                String name=entry.getName();
                require(!entry.isDirectory()&&seen.add(name)&&seen.size()<=MAX_FILES+1,"Duplicate or invalid archive entry.");
                require(name.equals("manifest.json")||allowed(name),"Unsupported backup entry: "+name);
                byte[] data=read(zip,name.equals("manifest.json")?64*1024:MAX_FILE);
                total+=data.length;require(total<=MAX_TOTAL,"Expanded backup exceeds the limit.");
                if(name.equals("manifest.json"))manifest=new JSONObject(new String(data,StandardCharsets.UTF_8));
                else{validatePayload(name,data);write(child(destination,name),data);}
            }
        }
        require(manifest!=null&&FORMAT.equals(manifest.optString("format"))&&manifest.optInt("version")==1,
            "Not a supported Hrirake player backup.");
        JSONArray entries=manifest.getJSONArray("files");
        require(entries.length()>0&&entries.length()<=MAX_FILES&&seen.size()==entries.length()+1,"Backup contents do not match manifest.");
        Set<String> expected=new HashSet<>();
        for(int i=0;i<entries.length();i++){
            JSONObject item=entries.getJSONObject(i);String name=item.getString("name");
            require(allowed(name)&&expected.add(name)&&seen.contains(name),"Missing or duplicate manifest entry.");
            byte[] data=bytes(child(destination,name),MAX_FILE);
            require(item.getLong("size")==data.length&&hash(data).equals(item.getString("sha256")),"Damaged backup: "+name);
        }
        // Replace only coherent whole slots, never a backup-only directory.
        for(String name:expected)if(name.startsWith("saveslot")){
            String slot=name.substring(0,name.indexOf('/'));
            require(expected.contains(slot+"/flags.sav")||expected.contains(slot+"/flags.txt"),
                "Save slot has no primary save: "+slot);
        }
        write(new File(destination,"manifest.json"),manifest.toString().getBytes(StandardCharsets.UTF_8));
        return manifest;
    }
    static void queue(Context c,File candidate)throws Exception {
        File pending=pending(c);require(!pending.exists(),"An import is already queued.");
        require(candidate.getParentFile().getCanonicalFile().equals(pending.getParentFile().getCanonicalFile()),
            "Wrong import staging directory.");
        require(candidate.renameTo(pending),"Cannot queue the validated backup.");
    }
    static Set<String> groups(JSONObject manifest)throws Exception {
        Set<String> groups=new TreeSet<>();JSONArray entries=manifest.getJSONArray("files");
        for(int i=0;i<entries.length();i++){
            String name=entries.getJSONObject(i).getString("name");
            if(!name.equals(CONTROLLER))groups.add(name.substring(0,name.indexOf('/')));
        }
        return groups;
    }
    static JSONObject json(File file)throws Exception {
        return new JSONObject(new String(bytes(file,1024*1024),StandardCharsets.UTF_8));
    }
    static void rename(File from,File to)throws IOException {
        require(to.getParentFile().isDirectory()||to.getParentFile().mkdirs(),"Cannot create restore directory.");
        require(!to.exists()&&from.renameTo(to),"Cannot replace player data safely.");
    }
    // Only called on transfer-owned, canonically checked directories, never on
    // the application data root or arbitrary paths supplied by a document.
    static void removeOwned(File file)throws IOException {
        require(!Files.isSymbolicLink(file.toPath()),"Linked backup directory rejected.");
        if(file.isDirectory()){
            File[] entries=file.listFiles();require(entries!=null,"Cannot read backup directory.");
            for(File child:entries)removeOwned(child);
        }
        require(!file.exists()||file.delete(),"Cannot remove temporary backup data.");
    }
    static void recover(Context c,File txn)throws Exception {
        File journal=new File(txn,"journal.json");if(!journal.exists())return;
        JSONObject j=json(journal);
        if(!new File(txn,"committed").exists()){
            JSONArray list=j.getJSONArray("groups");
            for(int i=list.length()-1;i>=0;i--){
                JSONObject group=list.getJSONObject(i);String name=group.getString("name");
                require(name.matches("saveslot[0-4](_BeforeNoReturnPoint)?|TouchControls"),"Invalid recovery journal.");
                File dest=child(root(c),name),old=child(new File(txn,"old"),name),next=child(new File(txn,"next"),name);
                if(old.exists()){
                    // Preserve an interrupted replacement, rather than delete it.
                    if(dest.exists())rename(dest,child(new File(txn,"rejected"),name));
                    rename(old,dest);
                }else if(!group.getBoolean("existed")&&!next.exists()&&dest.exists())
                    rename(dest,child(new File(txn,"rejected"),name));
            }
            setMapping(c,j.getJSONObject("mappingBefore"));
        }else if(pending(c).exists())removeOwned(pending(c));
        rename(txn,new File(txn.getParentFile(),"rollback-"+UUID.randomUUID()));
    }
    static synchronized void applyPending(Context c)throws Exception {
        File txn=child(root(c),".hrirake-restore/current");
        if(!needsRestore(c))return;
        require(!unityStarted,"Close the game completely and reopen it before applying the import.");
        recover(c,txn);
        File pending=pending(c);if(!pending.exists())return;
        JSONObject manifest=json(new File(pending,"manifest.json"));
        // Revalidate every staged byte immediately before installation.
        JSONArray entries=manifest.getJSONArray("files");
        for(int i=0;i<entries.length();i++){
            JSONObject item=entries.getJSONObject(i);String name=item.getString("name");
            byte[] data=bytes(child(pending,name),MAX_FILE);validatePayload(name,data);
            require(data.length==item.getLong("size")&&hash(data).equals(item.getString("sha256")),"Queued backup changed.");
        }
        if(txn.exists())removeOwned(txn); // Only incomplete preparation without a journal.
        require(txn.mkdirs(),"Cannot prepare restore transaction.");
        Set<String> groupNames=groups(manifest);JSONArray groupList=new JSONArray();
        for(String group:groupNames){
            File original=child(root(c),group),next=child(new File(txn,"next"),group);
            require(!original.exists()||original.isDirectory(),"Invalid destination save directory.");
            require(next.mkdirs(),"Cannot stage replacement.");
            // Keep the non-imported primary/backup touch layout if only one is
            // supplied. Saves, by contrast, replace the explicitly listed slot.
            if(group.equals("TouchControls")&&original.isDirectory())
                for(String n:new String[]{"layouts.json","layouts.json.bak"}){
                    File old=child(original,n);
                    if(old.exists())write(child(next,n),bytes(old,MAX_CONTROLS));
                }
            groupList.put(new JSONObject().put("name",group).put("existed",original.exists()));
        }
        for(int i=0;i<entries.length();i++){
            String name=entries.getJSONObject(i).getString("name");
            if(!name.equals(CONTROLLER))write(child(new File(txn,"next"),name),bytes(child(pending,name),MAX_FILE));
        }
        JSONObject before=mapping(c);
        validateMapping(before); // Refuse before replacing anything if rollback would be unsafe.
        JSONObject journal=new JSONObject().put("groups",groupList).put("mappingBefore",before);
        // Journal is flushed before any existing player directory is moved.
        File journalPending=new File(txn,"journal.pending");
        write(journalPending,journal.toString().getBytes(StandardCharsets.UTF_8));
        rename(journalPending,new File(txn,"journal.json"));
        try{
            for(String group:groupNames){
                File dest=child(root(c),group);
                if(dest.exists())rename(dest,child(new File(txn,"old"),group));
                rename(child(new File(txn,"next"),group),dest);
            }
            File controls=new File(pending,CONTROLLER);
            if(controls.exists())setMapping(c,new JSONObject(new String(bytes(controls,MAX_CONTROLS),StandardCharsets.UTF_8)));
            File commitPending=new File(txn,"commit.pending");
            write(commitPending,new byte[]{1});
            rename(commitPending,new File(txn,"committed"));
        }catch(Exception failure){
            try{recover(c,txn);}catch(Exception rollback){failure.addSuppressed(rollback);}
            throw failure;
        }
        recover(c,txn); // Retains old directories and old mapping in rollback-*.
    }
    static synchronized void discardPending(Context c)throws Exception {
        require(!unityStarted,"Close and reopen the app before cancelling a queued import.");
        recover(c,child(root(c),".hrirake-restore/current"));
        if(pending(c).exists())removeOwned(pending(c));
    }
}
