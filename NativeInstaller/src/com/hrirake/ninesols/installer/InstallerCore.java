package com.hrirake.ninesols.installer;

import org.json.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/** Android-independent, bounded-memory encrypted distribution engine. */
public final class InstallerCore {
    public interface Platform {
        File obbDirectory(); File audioDirectory(); File stateDirectory();
        boolean online(); int connections(); boolean allowHttpForTests();
        boolean wasPaused(); void savePaused(boolean value); void changed();
        default DownloadOptions downloadOptions(){return new DownloadOptions(0,DownloadOptions.PRIMARY,false);}
        default String installationIdentity(){return "";}
        default boolean requireFreshDownload(){return false;}
        default String offlineReason(){return "Network interrupted — waiting for reconnection";}
    }
    public static final class Status {
        public volatile String stage="Preparing installation", error="", server="Primary";
        public volatile long verified=0, total=0, network=0, started=System.currentTimeMillis();
        public volatile boolean complete=false, running=false, paused=false;
    }
    static final class Spec {
        int id; String path, sha; long offset, size; File destination, staged, legacy; boolean valid, fresh;
        File source(){return destination.isFile()?destination:legacy!=null?legacy:destination;}
        File data() { return fresh&&!valid ? staged : valid ? destination : staged.exists()?staged:source(); }
    }
    final Platform platform;
    final JSONObject manifest;
    final byte[] key, versionHash;
    final String version, manifestHash;
    final ArrayList<Spec> files=new ArrayList<>();
    final JSONArray chunks;
    final BitSet done=new BitSet();
    final Object signal=new Object(), checkpointLock=new Object(), slotLock=new Object();
    final AtomicBoolean active=new AtomicBoolean(false);
    final AtomicLong networkBytes=new AtomicLong();
    final AtomicLong policyGeneration=new AtomicLong();
    final Set<HttpURLConnection> requests=Collections.synchronizedSet(new HashSet<HttpURLConnection>());
    final File journal, completeRecord;
    volatile boolean paused, cancelled;
    volatile long providerWaitUntil;
    boolean freshDownload;
    int occupied;
    public final Status status=new Status();

    public InstallerCore(String json, byte[] releaseKey, Platform owner) throws Exception {
        platform=owner; key=releaseKey.clone(); manifest=new JSONObject(json);
        version=manifest.getString("version"); manifestHash=hex(sha(json.getBytes("UTF-8")));
        versionHash=sha(version.getBytes("UTF-8")); chunks=manifest.getJSONArray("chunks");
        if(key.length!=32 || !manifest.getString("cipher").equals("AES-256-GCM"))
            throw new IOException("Unsupported encrypted release");
        owner.stateDirectory().mkdirs();
        journal=new File(owner.stateDirectory(),"progress-"+version+".json");
        completeRecord=new File(owner.stateDirectory(),"installation-complete.json");
        long next=0;
        JSONArray list=manifest.getJSONArray("files");
        HashSet<String> destinations=new HashSet<>();
        for(int i=0;i<list.length();i++) {
            JSONObject f=list.getJSONObject(i); Spec s=new Spec();
            s.id=f.getInt("id"); s.path=f.getString("path"); s.sha=f.getString("sha256");
            s.offset=f.getLong("offset"); s.size=f.getLong("size");
            if(s.id!=i || s.offset!=next || s.size<0 || s.sha.length()!=64) throw new IOException("Invalid file inventory");
            String storage=f.getString("storage");
            if(!storage.equals("obb")&&!storage.equals("audio")) throw new IOException("Unknown storage target");
            File root=storage.equals("obb")?owner.obbDirectory():owner.audioDirectory();
            s.destination=safeFile(root,s.path);
            if(!destinations.add(s.destination.getCanonicalPath())) throw new IOException("Duplicate destination");
            s.staged=safeFile(root,s.path+".nsinstall-"+version);
            // Version-code upgrades change Unity's expansion filename. Reuse the
            // old receipt's exact OBB as a hash-checked source, never as proof of
            // completion. No wildcard deletion or unverified rename is allowed.
            if(storage.equals("obb") && manifest.has("package")) {
                JSONObject old=readJson(completeRecord);
                JSONArray oldFiles=old==null?null:old.optJSONArray("files");
                if(oldFiles!=null)for(int j=0;j<oldFiles.length();j++){
                    JSONObject prior=oldFiles.optJSONObject(j);
                    String name=prior==null?"":prior.optString("path");
                    if(!name.equals(s.path)&&name.matches("main\\.[0-9]+\\."+
                            Pattern.quote(manifest.getString("package"))+"\\.obb")) {
                        File candidate=safeFile(root,name);
                        if(candidate.isFile()){s.legacy=candidate;break;}
                    }
                }
            }
            files.add(s); next+=s.size;
        }
        status.total=manifest.getLong("totalPlainBytes");
        if(next!=status.total || chunks.length()==0) throw new IOException("Invalid release size");
        long expected=0;
        for(int c=0;c<chunks.length();c++) {
            JSONObject chunk=chunks.getJSONObject(c);
            if(chunk.getInt("index")!=c || chunk.getLong("offset")!=expected)
                throw new IOException("Non-contiguous chunk inventory");
            JSONArray records=chunk.getJSONArray("records"); long co=0, plain=0;
            if(records.length()>256) throw new IOException("Too many records");
            for(int r=0;r<records.length();r++) {
                JSONObject rec=records.getJSONObject(r); int n=rec.getInt("plainSize");
                if(n<=0 || n>4*1024*1024 || rec.getInt("cipherSize")!=n+16 ||
                   rec.getLong("plainOffset")!=expected+plain || rec.getLong("cipherOffset")!=co)
                    throw new IOException("Invalid encrypted record boundaries");
                plain+=n; co+=n+16;
            }
            if(plain!=chunk.getLong("plainSize") || co!=chunk.getLong("size"))
                throw new IOException("Invalid chunk size");
            expected+=plain;
        }
        if(expected!=status.total) throw new IOException("Incomplete chunk map");
        paused=owner.wasPaused(); status.paused=paused;
    }
    static File safeFile(File root,String name) throws IOException {
        if(name.length()==0 || name.startsWith("/") || name.contains("\\") || name.contains(":"))
            throw new IOException("Unsafe destination");
        for(String p:name.split("/")) if(p.equals("..")||p.equals(".")) throw new IOException("Unsafe destination");
        File file=new File(root,name);
        String prefix=root.getCanonicalPath()+File.separator;
        if(!file.getCanonicalPath().startsWith(prefix)) throw new IOException("Escaping destination");
        return file;
    }
    JSONObject readJson(File f) {
        try { if(!f.isFile()||f.length()>4*1024*1024) return null;
            return new JSONObject(new String(readAll(f),"UTF-8")); } catch(Exception e) { return null; }
    }
    JSONObject trustedReceipt() {
        JSONObject record=readJson(completeRecord);
        return record!=null && version.equals(record.optString("version")) &&
            manifestHash.equals(record.optString("manifestSha256")) &&
            record.optInt("validationSchema",0)==2 &&
            platform.installationIdentity().equals(record.optString("installationIdentity")) &&
            (!platform.requireFreshDownload()||hasFreshReceipt(record)) ? record : null;
    }
    boolean hasFreshReceipt(JSONObject record){
        return record!=null&&version.equals(record.optString("version"))&&
            manifestHash.equals(record.optString("manifestSha256"))&&
            manifestHash.equals(record.optString("freshDownloadManifestSha256"))&&
            record.optInt("validationSchema",0)==2;
    }
    public boolean lightweightValid() {
        JSONObject previous=trustedReceipt();
        if(previous==null) return false;
        JSONArray metadata=previous.optJSONArray("files");
        if(metadata==null||metadata.length()!=files.size()) return false;
        for(int i=0;i<files.size();i++) {
            Spec s=files.get(i); JSONObject m=metadata.optJSONObject(i);
            if(m==null || !s.path.equals(m.optString("path")) || s.size!=m.optLong("size",-1) ||
               !s.destination.isFile() || s.destination.length()!=s.size ||
               s.destination.lastModified()!=m.optLong("modified",-1) ||
               !s.sha.equals(m.optString("sha256"))) return false;
        }
        return true; // No network, whole-file hashing or repair UI on this path.
    }
    public void pause(boolean value) {
        paused=value; status.paused=value; platform.savePaused(value);
        if(value) disconnectRequests();
        synchronized(signal){signal.notifyAll();}
        platform.changed();
    }
    public void networkChanged() { synchronized(signal){signal.notifyAll();} }
    public void optionsChanged() {
        policyGeneration.incrementAndGet();disconnectRequests();networkChanged();
        synchronized(slotLock){slotLock.notifyAll();}
    }
    public void cancel() { cancelled=true; disconnectRequests(); synchronized(signal){signal.notifyAll();} }
    void disconnectRequests() {
        synchronized(requests){for(HttpURLConnection c:requests)c.disconnect();}
    }
    void stage(String value) { status.stage=value; status.network=networkBytes.get(); platform.changed(); }
    void awaitReady() throws Exception {
        while(true) {
            if(cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            long wait=providerWaitUntil-System.currentTimeMillis();
            if(!paused && platform.online() && wait<=0) return;
            status.stage=paused?"Paused — progress saved":!platform.online()?
                platform.offlineReason():"Server rate limit — waiting before retry";
            platform.changed();
            synchronized(signal){signal.wait(Math.min(1000,wait>0?wait:1000));}
        }
    }
    public void run() {
        if(!active.compareAndSet(false,true)) return;
        status.running=true; status.complete=false; status.error=""; cancelled=false; status.started=System.currentTimeMillis();
        ExecutorService workers=null;
        try {
            if(lightweightValid()) { status.complete=true; return; }
            prepare();
            if(allFilesValid()) { commitReceipt(); status.complete=true; return; }
            workers=Executors.newFixedThreadPool(8);
            ArrayList<Future<?>> jobs=new ArrayList<>();
            for(int c=0;c<chunks.length();c++) {
                final int index=c, count=chunks.getJSONObject(c).getJSONArray("records").length();
                // Disjoint record-aligned ranges allow all eight connections even
                // within one chunk. Each partial/journal bit has exactly one writer.
                for(int from=0;from<count;from+=32) {
                    final int first=from,last=Math.min(count,from+32),lane=from/32+c;
                    jobs.add(workers.submit(new Callable<Void>() { public Void call() throws Exception {
                        downloadRange(index,first,last,lane); return null;
                    }}));
                }
            }
            for(Future<?> job:jobs) job.get();
            for(int c=0;c<chunks.length();c++)verifyChunk(c);
            stage("Verifying reconstructed game files");
            for(Spec s:files) {
                if(s.valid) continue;
                if(s.staged.length()!=s.size || !hashFile(s.staged).equals(s.sha))
                    throw new IOException("Reconstructed checksum failed: "+s.path);
            }
            stage("Installing verified files");
            for(Spec s:files) if(!s.valid) {
                if(!s.staged.renameTo(s.destination)) throw new IOException("Atomic installation failed: "+s.path);
                s.valid=true;
            }
            commitReceipt(); status.complete=true; stage("Installation complete");
        } catch(Exception e) {
            cancelled=true; disconnectRequests();
            Throwable reason=e instanceof ExecutionException && e.getCause()!=null?e.getCause():e;
            status.error=reason instanceof InterruptedException?"Installation stopped; progress is saved":
                String.valueOf(reason.getMessage());
            stage("Installation needs attention");
        } finally {
            if(workers!=null) {
                workers.shutdownNow();
                try {
                    if(!workers.awaitTermination(45,TimeUnit.SECONDS)) {
                        status.error="Downloads are still stopping. Close and reopen the app to resume safely.";
                        platform.changed();
                        // Do not allow a second engine run while a writer is alive.
                        return;
                    }
                }
                catch(InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            status.running=false; active.set(false); platform.changed();
        }
    }
    boolean allFilesValid(){for(Spec s:files)if(!s.valid)return false;return true;}
    void prepare() throws Exception {
        synchronized(done){done.clear();}
        freshDownload=platform.requireFreshDownload()&&!hasFreshReceipt(readJson(completeRecord));
        stage(freshDownload?"Fresh game download — saved games kept":"Checking existing installation");
        JSONObject saved=readJson(journal);
        boolean resumeFresh=saved!=null&&manifestHash.equals(saved.optString("manifestSha256"))&&
            saved.optBoolean("freshDownload",false);
        JSONObject previous=trustedReceipt();
        JSONArray metadata=previous==null?null:previous.optJSONArray("files");
        for(Spec s:files) {
            s.valid=false;
            s.fresh=freshDownload;
            if(!s.destination.getParentFile().isDirectory()&&!s.destination.getParentFile().mkdirs())
                throw new IOException("Cannot access app storage");
            if(!freshDownload&&s.destination.isFile()&&s.destination.length()==s.size) {
                JSONObject m=metadata!=null&&s.id<metadata.length()?metadata.optJSONObject(s.id):null;
                s.valid=m!=null&&s.path.equals(m.optString("path"))&&s.size==m.optLong("size",-1)&&
                    s.sha.equals(m.optString("sha256"))&&s.destination.lastModified()==m.optLong("modified",-1);
                if(!s.valid) s.valid=hashFile(s.destination).equals(s.sha);
            }
        }
        if(allFilesValid()) return;
        BitSet candidates=new BitSet();
        if(saved!=null&&manifestHash.equals(saved.optString("manifestSha256"))&&
                (!freshDownload||resumeFresh)) {
            JSONArray ids=saved.optJSONArray("done");
            if(ids!=null) for(int i=0;i<ids.length();i++) {
                int id=ids.optInt(i,-1);
                if(id>=0&&id<chunks.length()*256)candidates.set(id);
            }
        }
        for(int c=0;c<chunks.length();c++) {
            JSONArray records=chunks.getJSONObject(c).getJSONArray("records");
            for(int r=0;r<records.length();r++) {
                JSONObject record=records.getJSONObject(r);
                // The embedded hotfix manifest explicitly pins every OBB chunk.
                // Reuse only records authenticated during this hotfix session.
                JSONObject policy=manifest.optJSONObject("updatePolicy");
                boolean required=false;
                if("nsv1.4.1".equals(version)&&policy!=null) {
                    JSONArray forced=policy.optJSONArray("requiredChunks");
                    if(forced!=null)for(int f=0;f<forced.length();f++)if(forced.optInt(f,-1)==c)required=true;
                }
                boolean existing=rangeHasExistingData(record.getLong("plainOffset"),record.getInt("plainSize"));
                if(required&&!candidates.get(c*256+r))continue;
                if(freshDownload ? resumeFresh&&candidates.get(c*256+r)&&existing :
                        existing||candidates.get(c*256+r)) {
                    try {
                        if(hex(sha(readRange(record.getLong("plainOffset"),record.getInt("plainSize"))))
                                .equals(record.getString("sha256"))) done.set(c*256+r);
                    } catch(IOException ignored) {}
                }
            }
        }
        long needed=32L*1024*1024;
        for(Spec s:files) if(!s.valid) needed+=s.size;
        for(int c=0;c<chunks.length();c++) {
            JSONArray records=chunks.getJSONObject(c).getJSONArray("records");
            for(int r=0;r<records.length();r++)if(done.get(c*256+r)) {
                JSONObject record=records.getJSONObject(r);
                for(Spec s:files) if(!s.valid)
                    needed-=overlap(s.offset,s.size,record.getLong("plainOffset"),record.getInt("plainSize"));
            }
        }
        long available=Math.min(platform.obbDirectory().getUsableSpace(),platform.audioDirectory().getUsableSpace());
        if(available<needed) throw new IOException("Insufficient storage: need "+format(needed)+", available "+format(available));
        JSONObject oldReceipt=readJson(completeRecord);
        boolean upgrade=oldReceipt!=null&&(!version.equals(oldReceipt.optString("version"))||
            !manifestHash.equals(oldReceipt.optString("manifestSha256"))||
            !platform.installationIdentity().equals(oldReceipt.optString("installationIdentity")));
        if(upgrade&&!freshDownload)for(Spec s:files)if(!s.valid&&!s.staged.exists()&&s.source().isFile())needed+=s.source().length();
        if(available<needed)throw new IOException("Insufficient storage for safe update: need "+format(needed));
        for(Spec s:files) if(!s.valid&&freshDownload&&!resumeFresh&&s.staged.exists()) {
            // Only our exact staging paths. Never truncate/delete an installed
            // resource (or any save) to make space before verification.
            try(RandomAccessFile staged=new RandomAccessFile(s.staged,"rw")){
                staged.setLength(0);staged.getFD().sync();
            }
        }
        for(Spec s:files) if(!s.valid&&!s.staged.exists()) {
            if(freshDownload){
                if(!s.staged.createNewFile())throw new IOException("Cannot create fresh staging file: "+s.path);
                continue;
            }
            if(s.source().isFile()) {
                if(upgrade||s.legacy!=null)copy(s.source(),s.staged);
                else if(!s.destination.renameTo(s.staged))throw new IOException("Cannot stage damaged file for repair");
            }
            else if(!s.staged.createNewFile()) throw new IOException("Cannot create staging file: "+s.path);
        }
        for(Spec s:files) if(!s.valid&&s.staged.length()>s.size) {
            try(RandomAccessFile staged=new RandomAccessFile(s.staged,"rw")) {
                staged.setLength(s.size);staged.getFD().sync();
            }
        }
        saveJournal(); updateVerified();
    }
    boolean rangeInValidFiles(long start,int count) {
        long end=start+count;
        for(Spec s:files)if(s.offset<end&&s.offset+s.size>start&&!s.valid)return false;
        return true;
    }
    boolean rangeHasExistingData(long start,int count) {
        long end=start+count;
        for(Spec s:files) if(s.offset<end&&s.offset+s.size>start) {
            File data=s.data();long required=Math.min(end,s.offset+s.size)-s.offset;
            if(!data.isFile()||data.length()<required)return false;
        }
        return true;
    }
    static long overlap(long a,long n,long b,long m){return Math.max(0,Math.min(a+n,b+m)-Math.max(a,b));}
    byte[] readRange(long start,int count) throws IOException {
        byte[] bytes=new byte[count]; int consumed=0;
        for(Spec s:files) {
            long low=Math.max(start,s.offset), high=Math.min(start+count,s.offset+s.size);
            if(high<=low)continue;
            int n=(int)(high-low);
            try(RandomAccessFile f=new RandomAccessFile(s.data(),"r")){
                f.seek(low-s.offset);f.readFully(bytes,(int)(low-start),n);
            }
            consumed+=n;
        }
        if(consumed!=count)throw new IOException("Incomplete staged range");
        return bytes;
    }
    void writeRange(long start,byte[] bytes) throws IOException {
        for(Spec s:files) {
            long low=Math.max(start,s.offset),high=Math.min(start+bytes.length,s.offset+s.size);
            if(high<=low||s.valid)continue;
            try(RandomAccessFile f=new RandomAccessFile(s.staged,"rw")){
                f.seek(low-s.offset);f.write(bytes,(int)(low-start),(int)(high-low));f.getFD().sync();
            }
        }
    }
    void saveJournal() throws Exception {
        synchronized(checkpointLock) {
            JSONArray ids=new JSONArray();
            synchronized(done){for(int n=done.nextSetBit(0);n>=0;n=done.nextSetBit(n+1))ids.put(n);}
            writeAtomic(journal,new JSONObject().put("manifestSha256",manifestHash)
                .put("freshDownload",freshDownload).put("done",ids).toString());
        }
    }
    void markDone(int c,int r) throws Exception {
        synchronized(done){done.set(c*256+r);}saveJournal();updateVerified();
    }
    void updateVerified() throws Exception {
        long bytes=0;
        synchronized(done){
            for(int c=0;c<chunks.length();c++){
                JSONArray records=chunks.getJSONObject(c).getJSONArray("records");
                for(int r=0;r<records.length();r++)if(done.get(c*256+r))bytes+=records.getJSONObject(r).getInt("plainSize");
            }
        }
        status.verified=bytes;status.network=networkBytes.get();platform.changed();
    }
    boolean isDone(int c,int r){synchronized(done){return done.get(c*256+r);}}
    byte[] crypt(int mode,int c,int r,JSONObject rec,byte[] input) throws Exception {
        Cipher aes=Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce=ByteBuffer.allocate(12).putInt(c).putLong(r).array();
        aes.init(mode,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,nonce));
        aes.updateAAD(ByteBuffer.allocate(52).put(versionHash).putInt(c).putInt(r)
            .putLong(rec.getLong("plainOffset")).putInt(rec.getInt("plainSize")).array());
        return aes.doFinal(input);
    }
    File part(int c,int r){return new File(platform.stateDirectory(),"record-"+version+"-"+c+"-"+r+".part");}
    void acceptRecord(int c,int r,JSONObject rec,File part) throws Exception {
        byte[] encrypted=readAll(part);
        if(encrypted.length!=rec.getInt("cipherSize")||!hex(sha(encrypted)).equals(rec.getString("cipherSha256"))) {
            part.delete();throw new IOException("Encrypted record checksum failed; retrying only this record");
        }
        byte[] plain=crypt(Cipher.DECRYPT_MODE,c,r,rec,encrypted);
        if(!hex(sha(plain)).equals(rec.getString("sha256"))) {
            part.delete();throw new IOException("Authenticated plaintext checksum failed");
        }
        writeRange(rec.getLong("plainOffset"),plain);markDone(c,r);
        if(!part.delete()&&part.exists())throw new IOException("Cannot clean verified record staging");
    }
    void downloadChunk(int c) throws Exception {
        downloadRange(c,0,chunks.getJSONObject(c).getJSONArray("records").length(),c);
        verifyChunk(c);
    }
    void downloadRange(int c,int from,int until,int lane) throws Exception {
        JSONObject chunk=chunks.getJSONObject(c);JSONArray records=chunk.getJSONArray("records");
        int failures=0;
        while(true) {
            int first=from;while(first<until&&isDone(c,first))first++;
            if(first==until)break;
            awaitReady(); JSONObject record=records.getJSONObject(first);
            File partial=part(c,first);
            if(partial.exists()&&partial.length()>record.getInt("cipherSize"))partial.delete();
            if(partial.length()==record.getInt("cipherSize")) {
                try{acceptRecord(c,first,record,partial);continue;}catch(Exception e){failures++;if(failures>8)throw e;continue;}
            }
            int last=first;while(last+1<until&&!isDone(c,last+1))last++;
            long start=record.getLong("cipherOffset")+partial.length();
            JSONObject endRecord=records.getJSONObject(last);
            long end=endRecord.getLong("cipherOffset")+endRecord.getInt("cipherSize")-1;
            HttpURLConnection connection=null;boolean slot=false;
            long generation=policyGeneration.get();
            try {
                synchronized(slotLock){
                    while(occupied>=Math.max(1,Math.min(8,platform.connections()))&&!cancelled)slotLock.wait(500);
                    if(cancelled)throw new InterruptedException();occupied++;slot=true;
                }
                awaitReady();
                boolean fallback=platform.downloadOptions().useMirror(lane,failures);
                String address=chunk.getString(fallback?"fallback":"primary");
                status.server=fallback?"Fallback":"Primary";stage("Downloading encrypted game data");
                connection=open(address,start,end,chunk.getLong("size"));
                requests.add(connection);
                try(InputStream input=connection.getInputStream()){
                    byte[] buffer=new byte[64*1024];
                    for(int r=first;r<=last;r++) {
                        awaitReady();JSONObject rec=records.getJSONObject(r);File target=part(c,r);
                        long remaining=rec.getInt("cipherSize")-target.length();
                        try(FileOutputStream output=new FileOutputStream(target,true)){
                            while(remaining>0){
                                 if(paused||cancelled||!platform.online()||generation!=policyGeneration.get())
                                     throw new IOException("Connection interrupted; byte progress saved");
                                int n=input.read(buffer,0,(int)Math.min(buffer.length,remaining));
                                if(n<0)throw new EOFException("Incomplete server response");
                                output.write(buffer,0,n);remaining-=n;networkBytes.addAndGet(n);
                                status.network=networkBytes.get();
                            }
                            output.getFD().sync();
                        }
                        acceptRecord(c,r,rec,target);
                    }
                }
                failures=0;
            } catch(Exception e) {
                if(cancelled||e instanceof InterruptedException)throw e;
                if(generation!=policyGeneration.get())continue;
                if(paused||!platform.online()){awaitReady();continue;}
                failures++;
                if(failures>8)throw new IOException("Both servers failed after retries: "+e.getMessage(),e);
                stage("Retrying download — "+(failures%2==1?"switching to fallback":"primary server"));
                synchronized(signal){signal.wait(Math.min(30000,500L*(1L<<Math.min(failures,6))));}
            } finally {
                if(connection!=null){requests.remove(connection);connection.disconnect();}
                if(slot)synchronized(slotLock){occupied--;slotLock.notifyAll();}
            }
        }
    }
    void verifyChunk(int c) throws Exception {
        JSONObject chunk=chunks.getJSONObject(c);JSONArray records=chunk.getJSONArray("records");
        // Resumed ciphertext prefixes need not be kept on disk: GCM is
        // deterministic for this unique nonce, so reconstruct and hash them.
        stage("Verifying encrypted chunk "+(c+1));
        MessageDigest encrypted=MessageDigest.getInstance("SHA-256"),plain=MessageDigest.getInstance("SHA-256");
        for(int r=0;r<records.length();r++) {
            if(cancelled||Thread.currentThread().isInterrupted())throw new InterruptedException();
            JSONObject rec=records.getJSONObject(r);byte[] bytes=readRange(rec.getLong("plainOffset"),rec.getInt("plainSize"));
            plain.update(bytes);encrypted.update(crypt(Cipher.ENCRYPT_MODE,c,r,rec,bytes));
        }
        if(!hex(plain.digest()).equals(chunk.getString("plainSha256"))||
           !hex(encrypted.digest()).equals(chunk.getString("sha256")))throw new IOException("Completed chunk integrity failed");
    }
    HttpURLConnection open(String address,long start,long end,long total) throws Exception {
        URL url=new URL(address);
        for(int redirects=0;redirects<9;redirects++) {
            if(!url.getProtocol().equals("https")&&!(platform.allowHttpForTests()&&url.getProtocol().equals("http")))
                throw new IOException("HTTPS is required");
            HttpURLConnection c=(HttpURLConnection)url.openConnection();
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(15000);c.setReadTimeout(20000);
            c.setRequestProperty("Accept-Encoding","identity");c.setRequestProperty("User-Agent","NineSols-Hrirake-Installer/1");
            c.setRequestProperty("Range","bytes="+start+"-"+end);
            int status=c.getResponseCode();
            if(status==301||status==302||status==303||status==307||status==308){
                String location=c.getHeaderField("Location");c.disconnect();
                if(location==null)throw new IOException("Redirect without location");url=new URL(url,location);continue;
            }
            if(status==429||(status==403&&("0".equals(c.getHeaderField("X-RateLimit-Remaining"))||
                    c.getHeaderField("Retry-After")!=null))) {
                String retry=c.getHeaderField("Retry-After");long delay=60000;
                if(retry!=null) {
                    try{delay=Math.max(1000,Long.parseLong(retry)*1000);}catch(Exception ignored){
                        try{delay=Math.max(1000,new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z",Locale.US)
                            .parse(retry).getTime()-System.currentTimeMillis());}catch(Exception ignored2){}
                    }
                }
                providerWaitUntil=Math.max(providerWaitUntil,System.currentTimeMillis()+delay);
                c.disconnect();throw new IOException("Provider rate limit; respecting retry delay");
            }
            if(status!=206) {c.disconnect();throw new IOException("Expected HTTP 206, received "+status+"; response NOT appended");}
            String range=c.getHeaderField("Content-Range");
            Matcher match=Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)").matcher(range==null?"":range);
            if(!match.matches()||Long.parseLong(match.group(1))!=start||Long.parseLong(match.group(2))!=end||
                    Long.parseLong(match.group(3))!=total) {
                c.disconnect();throw new IOException("Invalid Content-Range; response NOT appended");
            }
            String lengthHeader=c.getHeaderField("Content-Length");
            long length=lengthHeader==null?-1:Long.parseLong(lengthHeader);
            if(length>=0&&length!=end-start+1){c.disconnect();throw new IOException("Incorrect range length");}
            String encoding=c.getHeaderField("Content-Encoding");
            if(encoding!=null&&!encoding.equalsIgnoreCase("identity")) {
                c.disconnect();throw new IOException("Encoded range response is not safe to append");
            }
            return c;
        }
        throw new IOException("Too many redirects");
    }
    void commitReceipt() throws Exception {
        boolean freshlyVerified=freshDownload||hasFreshReceipt(readJson(completeRecord));
        JSONArray metadata=new JSONArray();
        for(Spec s:files)metadata.put(new JSONObject().put("path",s.path).put("size",s.size)
            .put("modified",s.destination.lastModified()).put("sha256",s.sha));
        writeAtomic(completeRecord,new JSONObject().put("version",version).put("manifestSha256",manifestHash)
            .put("validationSchema",2).put("installationIdentity",platform.installationIdentity())
            .put("freshDownloadManifestSha256",freshlyVerified?manifestHash:"")
            .put("files",metadata).toString());
        status.verified=status.total;journal.delete();
        // Only exact installer-owned paths for this release are eligible.
        // No recursive cleanup of app files, saves, audio or other OBBs.
        for(Spec s:files)if(s.valid&&s.staged.exists())s.staged.delete();
        for(Spec s:files)if(s.valid&&s.legacy!=null&&s.legacy.exists())s.legacy.delete();
        for(int c=0;c<chunks.length();c++) {
            JSONArray records=chunks.getJSONObject(c).getJSONArray("records");
            for(int r=0;r<records.length();r++)part(c,r).delete();
        }
    }
    static void writeAtomic(File path,String content)throws Exception {
        File temporary=new File(path.getPath()+".new");
        try(FileOutputStream out=new FileOutputStream(temporary)){out.write(content.getBytes("UTF-8"));out.getFD().sync();}
        if(!temporary.renameTo(path))throw new IOException("Cannot commit installation record");
    }
    static void copy(File source,File target)throws IOException {
        try(InputStream in=new FileInputStream(source);FileOutputStream out=new FileOutputStream(target)){
            byte[] buffer=new byte[1024*1024];int n;while((n=in.read(buffer))!=-1)out.write(buffer,0,n);out.getFD().sync();
        }
    }
    static byte[] readAll(File file)throws IOException {
        if(file.length()>8*1024*1024)throw new IOException("Oversized record/metadata");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(InputStream in=new FileInputStream(file)){byte[] buffer=new byte[65536];int n;
            while((n=in.read(buffer))!=-1)bytes.write(buffer,0,n);}
        return bytes.toByteArray();
    }
    static byte[] sha(byte[] value)throws Exception{return MessageDigest.getInstance("SHA-256").digest(value);}
    static String hashFile(File file)throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(file)){byte[] buffer=new byte[1024*1024];int n;
            while((n=in.read(buffer))!=-1)digest.update(buffer,0,n);}
        return hex(digest.digest());
    }
    static String hex(byte[] value){StringBuilder out=new StringBuilder();for(byte b:value)out.append(String.format(Locale.US,"%02x",b&255));return out.toString();}
    public static String format(long bytes){return String.format(Locale.US,"%.2f GB",bytes/1000000000d);}
}
