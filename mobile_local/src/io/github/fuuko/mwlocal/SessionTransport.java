package io.github.fuuko.mwlocal;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/** Called only on the bundled Mobile port. Never expose the pairing secret or attachment bytes to remote HTML. */
final class SessionTransport {
    private static final int MIB=1024*1024, LIMIT=32*MIB, SINGLE=10*MIB;
    private static final int TICKET_LIFETIME=120_000;
    private static final Map<Activity,Pending> incoming=new WeakHashMap<>();
    private final Activity host;
    private Vault vault;
    SessionTransport withVault(Vault storage){vault=storage;return this;}
    private final String token;
    private final AtomicBoolean stop;
    private static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    private static String hex(byte[] b){
        StringBuilder s=new StringBuilder();
        for(byte x:b)s.append(Integer.toHexString(256+(x&255)).substring(1));
        return s.toString();
    }
    static String digest(byte[] b)throws Exception{return hex(MessageDigest.getInstance("SHA-256").digest(b));}

    // Android JSON does not promise object iteration order. A retry (including via the
    // relay) must identify the same transfer even after the local snapshot was reloaded.
    static String identity(JSONObject packet)throws Exception{
        MessageDigest sha=MessageDigest.getInstance("SHA-256");
        update(sha,packet);
        return hex(sha.digest());
    }
    private static void update(MessageDigest sha,Object value)throws Exception{
        if(value instanceof JSONObject){
            JSONObject o=(JSONObject)value;
            SortedSet<String> keys=new TreeSet<>();
            for(Iterator<String> it=o.keys();it.hasNext();)keys.add(it.next());
            sha.update((byte)'{');
            for(String key:keys){
                update(sha,key);
                update(sha,o.get(key));
            }
            sha.update((byte)'}');
        }else if(value instanceof JSONArray){
            JSONArray a=(JSONArray)value;
            sha.update((byte)'[');
            for(int i=0;i<a.length();i++)update(sha,a.get(i));
            sha.update((byte)']');
        }else{
            byte[] data=bytes(value instanceof Number ? JSONObject.numberToString((Number)value) : String.valueOf(value));
            sha.update((byte)(value instanceof String?'s':'v'));
            sha.update(bytes(Integer.toString(data.length)));
            sha.update((byte)':');
            sha.update(data);
        }
    }
    SessionTransport(Activity a,AtomicBoolean cancelled)throws IOException {
        host=a;stop=cancelled;
        token=a.getSharedPreferences("mw-remote",Context.MODE_PRIVATE).getString("token","");
        if(token.length()<32)throw new IOException("请先在 Workstation 设置中连接电脑");
    }
    private byte[] key(String purpose)throws Exception {
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(bytes(token),"HmacSHA256"));
        return mac.doFinal(bytes("mw-session-1/"+purpose));
    }
    private void check()throws IOException {
        if(stop.get()||Thread.currentThread().isInterrupted())throw new IOException("已停止接续");
        if(!token.equals(host.getSharedPreferences("mw-remote",Context.MODE_PRIVATE).getString("token","")))
            throw new IOException("电脑配对已更改，请重新选择会话");
    }
    private JSONObject request(String path,byte[] body,boolean inbox)throws Exception{
        check();
        HttpsURLConnection c=(HttpsURLConnection)new URL(io.github.fuuko.mw.WorkstationHost.sessionBase(host)+path).openConnection();
        try{
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);
            c.setConnectTimeout(12000);c.setReadTimeout(120000);
            c.setRequestProperty("Authorization","Bearer "+(inbox?Base64.getEncoder().encodeToString(key("mailbox")):token));
            c.setRequestProperty("X-Request-ID",UUID.randomUUID().toString());
            if(body!=null){
                c.setDoOutput(true);c.setRequestMethod("POST");c.setFixedLengthStreamingMode(body.length);
                c.setRequestProperty("Content-Type",inbox?"application/octet-stream":"application/json");
                try(OutputStream out=c.getOutputStream()){
                    for(int off=0;off<body.length;off+=65536){
                        check();out.write(body,off,Math.min(65536,body.length-off));
                    }
                }
            }
            int status=c.getResponseCode();
            if(status>=300 && status<400)throw new IOException("拒绝接续重定向");
            try(InputStream in=status>=400?c.getErrorStream():c.getInputStream()){
                ByteArrayOutputStream result=new ByteArrayOutputStream();
                if(in!=null){
                    byte[] buf=new byte[32768];int n;
                    while((n=in.read(buf))!=-1){
                        check();if(result.size()+n>LIMIT+MIB)throw new IOException("会话包过大");
                        result.write(buf,0,n);
                    }
                }
                JSONObject data;
                try{data=new JSONObject(result.toString("UTF-8"));}
                catch(JSONException e){throw new IOException("连接失败 ("+status+")，请检查电脑或暂存服务");}
                if(status!=200||data.has("error"))throw new IOException(data.optString("error","连接失败 "+status));
                check();return data;
            }
        }finally{c.disconnect();}
    }
    private byte[] read(File root,JSONObject q,String path)throws Exception{
        return read(root,q,path,host,stop);
    }
    private static byte[] read(File root,JSONObject q,String path,Activity host,AtomicBoolean stop)throws Exception{
        if(q.optBoolean("dev")){
            ByteArrayOutputStream out=new ByteArrayOutputStream(){
                public synchronized void write(byte[] b,int off,int len){
                    if(size()+len>10*MIB)throw new IllegalArgumentException("附件超过 10 MiB");
                    super.write(b,off,len);
                }
            };
            PhoneBridge.call(host,q.getString("project"),"download",new JSONObject().put("path",path),stop,null,null,out);
            return out.toByteArray();
        }
        File f=LocalTools.resolve(root,path);
        if(!Files.isRegularFile(f.toPath(),LinkOption.NOFOLLOW_LINKS)||f.length()>10*MIB)
            throw new IOException("找不到附件或文件超过 10 MiB："+path);
        try(InputStream in=Files.newInputStream(f.toPath(),LinkOption.NOFOLLOW_LINKS)){
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[65536];int n;
            while((n=in.read(b))!=-1){
                if(n+out.size()>10*MIB)throw new IOException("单个附件超过 10 MiB");
                out.write(b,0,n);
            }
            return out.toByteArray();
        }
    }
    // Keep the submitted version independent of subsequent edits in the project.
    private static String freeze(Vault db,String project,byte[] bytes)throws Exception{
        String hash=digest(bytes),id="asset:"+project+":"+hash;
        if(db.get(id)==null)db.put(id,new JSONObject().put("data",Base64.getEncoder().encodeToString(bytes)));
        return hash;
    }
    static String freeze(JSONObject q,File root,Activity host,AtomicBoolean stop,Vault db)throws Exception{
        return freeze(db,q.getString("project"),read(root,q,q.getString("path"),host,stop));
    }
    private JSONObject send(JSONObject q, File root)throws Exception{
        JSONObject packet=q.getJSONObject("packet");
        JSONArray files=packet.getJSONArray("files");
        if(files.length()>256)throw new IOException("会话附件超过 256 个");
        int size=0;
        for(int i=0;i<files.length();i++){
            check();
            JSONObject f=files.getJSONObject(i);
            String path=f.getString("path");
            validateName(f.getString("name"));
            byte[] b;
            if(f.has("snapshot")){
                String hash=f.getString("snapshot");
                f.remove("snapshot");
                if(!hash.matches("[0-9a-f]{64}"))throw new IOException("附件版本错误");
                JSONObject stored=(JSONObject)vault.get("asset:"+q.getString("project")+":"+hash);
                if(stored==null)throw new IOException("附件原件缺失，未改用当前版本");
                b=Base64.getDecoder().decode(stored.getString("data"));
                if(!hash.equals(digest(b)))throw new IOException("历史附件校验失败");
            }else b=read(root,q,path);
            if((size+=b.length)>20*MIB)throw new IOException("全部附件不能超过 20 MiB");
            f.remove("path");
            f.put("sha256",digest(b)).put("data",Base64.getEncoder().encodeToString(b));
        }
        packet.remove("id");
        String id=identity(packet);
        packet.put("id",id);
        byte[] raw=bytes(packet.toString());
        if(raw.length>LIMIT)throw new IOException("会话包超过 32 MiB，未传输");
        if(!q.optBoolean("stage")){
            JSONObject post=q.getJSONObject("destination");
            post.put("package",packet);
            return request("api/session/import",bytes(post.toString()),false);
        }
        byte[] iv=new byte[12];new SecureRandom().nextBytes(iv);
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key("content"),"AES"),new GCMParameterSpec(128,iv));
        c.updateAAD(bytes(id));
        byte[] sealed=new byte[12+c.getOutputSize(raw.length)];
        System.arraycopy(iv,0,sealed,0,12);
        c.doFinal(raw,0,raw.length,sealed,12);
        return request("inbox/"+id,sealed,true).put("id",id);
    }

    private static void validateName(String name)throws IOException{
        if(name.isEmpty() || name.length()>255 || bytes(name).length>255
                || name.matches("(?s).*[\\\\/:*?\"<>|\\p{Cntrl}].*")
                || name.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")
                || name.endsWith(" ") || name.endsWith("."))
            throw new IOException("附件名不适用于两端文件系统，请先核对文件名");
    }

    // Validate everything before publishing any files. Pending bytes never enter the
    // WebView, the project or a persistent queue. A rejected JS restore can just discard.
    static final class Pending {
        final String ticket=UUID.randomUUID().toString();
        final long deadline;
        final String project, packetId, pairing;
        final Map<String,byte[]> files=new LinkedHashMap<>();

        Pending(JSONObject packet,String project,String pairing,long now)throws Exception{
            this.project=project;
            this.pairing=pairing;
            this.deadline=now+TICKET_LIFETIME;
            packetId=packet.getString("id");
            if(!"desktop".equals(packet.getString("origin"))||packet.getInt("version")!=1
                    ||!packetId.matches("[A-Za-z0-9_-]{16,128}"))
                throw new IOException("电脑会话包版本或编号无效");
            JSONArray list=packet.getJSONArray("files");
            if(list.length()>256)throw new IOException("会话附件超过 256 个");
            Set<String> ids=new HashSet<>();
            int total=0;
            for(int i=0;i<list.length();i++){
                JSONObject f=list.getJSONObject(i);
                String name=f.getString("name"),key=f.getString("id");
                validateName(name);
                if(!key.matches("[A-Za-z0-9_-]{1,128}")||!ids.add(key))
                    throw new IOException("电脑附件编号无效");
                Object raw=f.remove("data");
                if(!(raw instanceof String)||((String)raw).length()>((SINGLE+2)/3)*4)
                    throw new IOException("电脑附件内容过大或无效");
                byte[] b;
                try{b=Base64.getDecoder().decode((String)raw);}
                catch(IllegalArgumentException e){throw new IOException("附件编码无效");}
                if(b.length>SINGLE||(total+=b.length)>20*MIB||!digest(b).equals(f.getString("sha256")))
                    throw new IOException("附件大小或校验值不符，未接续");
                String relative="MW-imports/"+packetId+"/"+i+"/"+name;
                files.put(relative,b);
                f.put("path",relative);
            }
            Set<String> refs=new HashSet<>();
            references(packet.getJSONObject("draft"),refs);
            JSONArray items=packet.getJSONArray("items");
            for(int i=0;i<items.length();i++)references(items.getJSONObject(i),refs);
            if(!refs.equals(ids))throw new IOException("附件清单与会话记录不一致");
            packet.put("ticket",ticket);
        }

        private static void references(JSONObject item,Set<String> refs)throws Exception{
            if(!item.has("attachments"))return;
            JSONArray ids=item.getJSONArray("attachments");
            Set<String> unique=new HashSet<>();
            for(int i=0;i<ids.length();i++){
                if(!(ids.get(i) instanceof String)||!unique.add(ids.getString(i)))
                    throw new IOException("附件引用异常");
            }
            refs.addAll(unique);
        }

        void validateCommit(JSONObject q,String pairing,long now)throws Exception{
            if(now>=deadline||!this.pairing.equals(pairing)||!project.equals(q.getString("project"))
                    ||q.optBoolean("dev")||!ticket.equals(q.getString("ticket")))
                throw new IOException("接续凭据已过期或项目已更改，请重新导入");
            String chatId=q.getJSONObject("chat").getString("id");
            JSONArray threads=q.getJSONObject("index").getJSONArray("threads");
            for(int i=0;i<threads.length();i++){
                JSONObject row=threads.getJSONObject(i);
                if(chatId.equals(row.getString("id")) && project.equals(row.optString("project"))
                        && packetId.equals(row.optString("transferId")) && "chat".equals(row.optString("mode")))
                    return;
            }
            throw new IOException("接续会话与目标项目不一致");
        }
    }

    private JSONObject receive(JSONObject q)throws Exception{
        JSONObject packet=request("api/session/export",bytes(q.getJSONObject("source").toString()),false)
            .getJSONObject("package");
        Pending staged=new Pending(packet,q.getString("project"),digest(bytes(token)),SystemClock.elapsedRealtime());
        check();
        synchronized(incoming){incoming.put(host,staged);}
        String ticket=staged.ticket;
        new Handler(Looper.getMainLooper()).postDelayed(()->{
            synchronized(incoming){incoming.values().removeIf(x->ticket.equals(x.ticket));}
        },TICKET_LIFETIME);
        return packet;
    }

    private Pending take(String ticket){
        synchronized(incoming){
            Pending item=incoming.get(host);
            return item!=null && item.ticket.equals(ticket)?incoming.remove(host):null;
        }
    }

    private static Object fileKey(Path p)throws IOException{
        BasicFileAttributes stat=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!stat.isRegularFile())throw new IOException("接续文件类型发生变化");
        // Some filesystems omit fileKey. Unwind additionally checks the exact file content.
        return stat.fileKey()!=null?stat.fileKey():Arrays.asList(stat.creationTime(),stat.lastModifiedTime(),stat.size());
    }

    // Only remove unpublished scratch files or the exact copies created here. Leave
    // pre-existing imports and user edits alone, even if the encrypted database is full.
    private void unwind(File root,Path base,Pending item,Map<String,Object> own,boolean published) {
        boolean safe=true;
        for(Map.Entry<String,byte[]> copy:item.files.entrySet()){
            String path=copy.getKey().substring(("MW-imports/"+item.packetId+"/").length());
            Path dest=base.resolve(path);
            try{
                if(published){
                    LocalTools.resolve(root,copy.getKey());
                    if(!own.get(path).equals(fileKey(dest)) ||
                            !Arrays.equals(copy.getValue(),read(root,new JSONObject(),copy.getKey()))){
                        safe=false;
                        continue;
                    }
                }
                Files.deleteIfExists(dest);
                Files.deleteIfExists(dest.getParent());
            }catch(Exception ignored){safe=false;}
        }
        if(safe)try{Files.deleteIfExists(base);}catch(IOException ignored){}
    }

    // Called on the same serialized writer as Vault.save. Prepare a private tree,
    // then expose all the bytes in one rename immediately before the DB transaction.
    boolean commit(JSONObject q,File root,Vault vault)throws Exception{
        Pending item=take(q.getString("ticket"));
        if(item==null)throw new IOException("接续凭据已失效，请重新接收");
        item.validateCommit(q,digest(bytes(token)),SystemClock.elapsedRealtime());
        check();
        if(vault.get("chat:"+q.getJSONObject("chat").getString("id"))!=null)
            throw new IOException("目标会话已存在，未覆盖");
        String prefix="MW-imports/"+item.packetId;
        Path target=LocalTools.resolve(root,prefix).toPath();
        Map<String,Object> own=new HashMap<>();
        Path scratch=null;
        boolean published=false,saved=false,createdParent=false;
        try{
            if(!item.files.isEmpty()){
                if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){
                    // A previous process may have stopped between the rename and SQLite commit.
                    for(Map.Entry<String,byte[]> copy:item.files.entrySet())
                        if(!Arrays.equals(copy.getValue(),read(root,q,copy.getKey())))
                            throw new IOException("目标附件已有修改，未覆盖");
                }else{
                    scratch=Files.createTempDirectory(host.getCacheDir().toPath(),"mw-session-");
                    for(Map.Entry<String,byte[]> copy:item.files.entrySet()){
                        check();
                        String path=copy.getKey().substring(prefix.length()+1);
                        Path dest=scratch.resolve(path);
                        Files.createDirectory(dest.getParent());
                        Files.write(dest,copy.getValue(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
                        own.put(path,fileKey(dest));
                    }
                    check();
                    if(!Files.exists(target.getParent(),LinkOption.NOFOLLOW_LINKS)){
                        Files.createDirectory(target.getParent());
                        createdParent=true;
                    }
                    LocalTools.resolve(root,prefix);
                    Files.move(scratch,target);
                    published=true;
                }
            }
            check();
            vault.save(q);
            saved=true;
            return true;
        }finally{
            if(!saved && scratch!=null)unwind(root,published?target:scratch,item,own,published);
            if(!saved && createdParent && Files.isDirectory(target.getParent(),LinkOption.NOFOLLOW_LINKS))
                try{Files.deleteIfExists(target.getParent());}catch(IOException ignored){}
        }
    }
    JSONObject call(JSONObject q,File root)throws Exception{
        switch(q.getString("action")){
            case "targets":return request("api/bootstrap",null,false);
            case "send":return send(q,root);
            case "receive":
                if(q.optBoolean("dev"))throw new IOException("请先切换到本机普通项目");
                return receive(q);
            case "discard":take(q.getString("ticket"));return new JSONObject().put("ok",true);
            default:throw new IOException("接续动作无效");
        }
    }
}
