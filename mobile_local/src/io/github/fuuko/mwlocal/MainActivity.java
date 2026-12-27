package io.github.fuuko.mwlocal;

import android.app.Activity;
import android.content.*;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import android.view.View;
import android.webkit.*;
import org.json.*;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity implements Termux.WakeHost {
    protected boolean integrated() { return false; }
    protected void attachWorkspace(WebView workspace) { setContentView(workspace); }
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private static final String HOME = ORIGIN+"/index.html";
    private final ExecutorService worker = Executors.newFixedThreadPool(4);
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private final Map<Integer,AtomicBoolean> running = new ConcurrentHashMap<>();
    private final Map<String,CompletableFuture<JSONObject>> cliQuestions = new ConcurrentHashMap<>();
    private WebView view;
    private WebMessagePort channel;
    private volatile boolean closed;
    private volatile Vault vault;
    private JSONObject pending;
    private PhoneCleanup cleanup;
    private TaskGrants grants;
    private UsbProfiles receiver;
    private android.app.AlertDialog receiving;
    private AtomicBoolean receiveCancelled;
    private int permissionRequest=-1;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        getWindow().setStatusBarColor(Color.parseColor(dark?"#141b1a":"#f6f7f5"));
        getWindow().setNavigationBarColor(Color.parseColor(dark?"#1b2422":"#ffffff"));
        if (!dark) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR |
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        view = new WebView(this);
        attachWorkspace(view);
        if(integrated())grants=new TaskGrants(this);
        WebView.setWebContentsDebuggingEnabled((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE)!=0);
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setDomStorageEnabled(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setSaveFormData(false);
        view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        view.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String url = r.getUrl().toString();
                if (url.startsWith(ORIGIN+"/") && "GET".equals(r.getMethod())) {
                    String path = url.substring(ORIGIN.length()+1);
                    if (path.matches("(?:index\\.html|[a-z]+\\.(?:css|js)|vendor/katex/(?:katex\\.min\\.(?:js|css)|fonts/[A-Za-z0-9_.-]+))")) {
                        String mime = path.endsWith(".js")?"application/javascript":path.endsWith(".css")?"text/css":
                            path.endsWith(".html")?"text/html":"font/woff2";
                        try {return new WebResourceResponse(mime,"UTF-8",getAssets().open(path));}
                        catch(IOException ignored){}
                    }
                }
                return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageFinished(WebView v,String url) {
                if (!HOME.equals(url) || !HOME.equals(v.getUrl()) || channel!=null) return;
                WebMessagePort[] pair = v.createWebMessageChannel();
                channel=pair[0];
                channel.setWebMessageCallback(new WebMessagePort.WebMessageCallback(){
                    @Override public void onMessage(WebMessagePort port,WebMessage msg) {
                        String raw = msg.getData();
                        if (!closed && raw!=null && HOME.equals(view.getUrl())) dispatch(raw);
                    }
                });
                v.postWebMessage(new WebMessage("mw",new WebMessagePort[]{pair[1]}), Uri.parse(ORIGIN));
            }
        });
        view.loadUrl(HOME);
    }

    @Override public void onBackPressed() {
        if (channel==null) super.onBackPressed();
        else channel.postMessage(new WebMessage("{\"back\":true}"));
    }
    // UI thread owns the prompt. Never start another app from a background task.
    private CompletableFuture<Boolean> wake;
    private android.app.AlertDialog wakeDialog;
    private boolean foreground, openingTermux;
    @Override protected void onResume() {
        super.onResume();
        foreground=true;
        if(openingTermux && wake!=null) wake.complete(true);
    }
    @Override protected void onPause() {
        foreground=false;
        stopReceiving();
        if(!openingTermux && wake!=null) wake.complete(false);
        super.onPause();
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if(focused && integrated() && !closed && channel!=null)
            channel.postMessage(new WebMessage("{\"phoneFocus\":true}"));
    }
    private void clearWake(CompletableFuture<Boolean> request) {
        if(wake!=request || request==null) return;
        request.complete(false);
        wake=null;
        openingTermux=false;
        if(wakeDialog!=null) wakeDialog.dismiss();
        wakeDialog=null;
    }
    @Override public void awaitTermux(boolean interactive, AtomicBoolean cancelled) throws Exception {
        CompletableFuture<Boolean> request=new CompletableFuture<>();
        runOnUiThread(()->{
            if(closed || !foreground || isFinishing() || cancelled.get() || request.isDone() || wake!=null){
                request.complete(false);
                return;
            }
            wake=request;
            wakeDialog=new android.app.AlertDialog.Builder(this)
                .setTitle("打开 Termux？")
                .setMessage(interactive ? "系统未确认启动。请查看终端，确认未执行后再返回重试。"
                                        : "系统限制了后台调用。打开后返回 MW 即可继续。")
                .setNegativeButton("取消",(d,w)->request.complete(false))
                .setOnCancelListener(d->request.complete(false))
                .setPositiveButton("打开 Termux",(d,w)->{
                    if(request.isDone() || !foreground || cancelled.get()){request.complete(false);return;}
                    try {
                        Intent open=getPackageManager().getLaunchIntentForPackage("com.termux");
                        if(open==null){request.complete(false);return;}
                        openingTermux=true;
                        startActivity(open);
                    } catch(RuntimeException e){request.complete(false);}
                }).show();
        });
        try {
            if(!request.get(90,TimeUnit.SECONDS) || cancelled.get() || closed)
                throw new IOException("未打开 Termux");
        } catch(TimeoutException timeout){
            throw new IOException("等待 Termux 超时，请返回重试");
        } finally {
            request.complete(false);
            runOnUiThread(()->clearWake(request));
        }
    }
    @Override public void onDestroy() {
        clearWake(wake);
        stopReceiving();
        if(cleanup!=null) cleanup.destroy();
        if(grants!=null)grants.destroy();
        closed=true;
        for(AtomicBoolean flag:running.values()) flag.set(true);
        worker.shutdownNow();
        writes.execute(()->{if(vault!=null) vault.close();});
        writes.shutdown();
        if (channel!=null) channel.close();
        view.destroy();
        super.onDestroy();
    }

    private void reply(int id,String kind,Object value) {
        try {
            String payload = new JSONObject().put("id",id).put(kind,value==null?JSONObject.NULL:value).toString();
            runOnUiThread(()->{if(!closed && channel!=null) channel.postMessage(new WebMessage(payload));});
        } catch(JSONException ignored){}
    }
    private String error(Exception e) {
        String s=e.getMessage();
        return s==null||s.trim().isEmpty()?e.getClass().getSimpleName():s.substring(0,Math.min(1600,s.length()));
    }
    private void stopReceiving(){
        if(receiveCancelled!=null) receiveCancelled.set(true);
        if(receiver!=null) receiver.close();
        if(receiving!=null) receiving.dismiss();
        receiving=null;
    }
    private void receiveProfiles(int id){
        if(!integrated() || !foreground || !hasWindowFocus() || receiver!=null || vault==null){
            reply(id,"error","请回到 Mobile 设置，结束上次接收后重试");return;
        }
        String pairing=getSharedPreferences("mw-remote",MODE_PRIVATE).getString("token","");
        if(pairing.length()<32){reply(id,"error","请先在 Workstation 配对这台电脑");return;}
        AtomicBoolean cancel=new AtomicBoolean();
        UsbProfiles usb=new UsbProfiles();
        receiving=new android.app.AlertDialog.Builder(this).setTitle("等待已配对的电脑")
            .setMessage("请在电脑端的「传送 API 来源」中确认发送。90 秒内接收一次，自动加密保存新来源，不覆盖旧来源。离开本页会取消等待。")
            .setNegativeButton("取消",(d,w)->stopReceiving())
            .setOnCancelListener(d->stopReceiving()).show();
        receiveCancelled=cancel;
        receiver=usb;
        worker.execute(()->{
            JSONObject result=null;
            try{
                JSONArray data=usb.receive(pairing,cancel);
                if(!cancel.get() && pairing.equals(getSharedPreferences("mw-remote",MODE_PRIVATE).getString("token",""))){
                    result=vault.importProfiles(data,()->usb.canCommit() && !cancel.get() &&
                        pairing.equals(getSharedPreferences("mw-remote",MODE_PRIVATE).getString("token","")));
                    usb.acknowledge();
                }
            }catch(Exception ignored){ /* never expose a provider or network exception */ }
            finally{usb.close();}
            JSONObject receipt=result;
            runOnUiThread(()->{
                if(receiver==usb){
                    receiver=null;receiveCancelled=null;
                    if(receiving!=null)receiving.dismiss();
                    receiving=null;
                }
                if(closed)return;
                if(receipt!=null)reply(id,"value",receipt);
                else reply(id,"error",cancel.get()?"已取消接收":"未导入。请核对配对、等待时间和重复来源");
            });
        });
    }
    private JSONObject askCli(int request,JSONObject card,AtomicBoolean flag,long deadline) throws Exception {
        String key=UUID.randomUUID().toString();
        CompletableFuture<JSONObject> pendingAnswer=new CompletableFuture<>();
        cliQuestions.put(key,pendingAnswer);
        try {
            reply(request,"question",new JSONObject().put("id",key).put("card",card));
            while(!closed && !flag.get()) {
                long remaining=deadline-SystemClock.elapsedRealtime();
                if(remaining<=0)throw new IOException("本轮已超时，请核对回答后再继续");
                try{return pendingAnswer.get(Math.min(remaining,250L),TimeUnit.MILLISECONDS);}
                catch(TimeoutException waiting){ /* Also observe cancellation without blocking the UI. */ }
            }
            throw new InterruptedIOException("已停止");
        } finally {cliQuestions.remove(key);}
    }
    private void dispatch(String raw) {
        int id;
        JSONObject q;
        String op;
        try {
            q=new JSONObject(raw);
            id=q.getInt("id");
            op=q.getString("op");
        } catch(JSONException e){return;}
        if ("cliAnswer".equals(op)) {
            // This dispatch runs on the bundled page's own port. Resolve on
            // the UI thread so four concurrent waiting tasks cannot deadlock.
            CompletableFuture<JSONObject> pendingAnswer=cliQuestions.get(q.optString("question_id"));
            if(!q.has("answer") || (!q.isNull("answer") && q.optJSONObject("answer")==null))
                reply(id,"error","回答格式无效");
            else if(pendingAnswer==null || !pendingAnswer.complete(q.optJSONObject("answer")))
                reply(id,"error","此提问已结束或已回答");
            else reply(id,"value",true);
            return;
        }
        if ("cancel".equals(op)) {
            AtomicBoolean flag=running.get(q.optInt("target"));
            if(flag!=null) flag.set(true);
            reply(id,"value",flag!=null);
            return;
        }
        if ("home".equals(op)) {moveTaskToBack(true);reply(id,"value",true);return;}
        if ("receiveProfiles".equals(op)){receiveProfiles(id);return;}
        // Only the packaged Mobile document receives this port. Keep native consent,
        // the directory grant and the result of the local action out of chat.
        if ("phoneTool".equals(op)) {
            try {
                if(!integrated() || !foreground || !hasWindowFocus() || isFinishing() || pending!=null)
                    throw new IOException("请回到 Mobile 前台并完成当前操作");
                String name=q.getString("name");
                JSONObject args=q.getJSONObject("args");
                if("file_cleanup".equals(name) && args.length()==0){
                    if(cleanup==null) cleanup=new PhoneCleanup(this);
                    cleanup.open();
                }else if("phone_control".equals(name)){
                    PhoneControl.open(this,args);
                }else throw new IOException("不支持的手机工具或参数");
                reply(id,"value",new JSONObject().put("ok",true).put("opened",true)
                        .put("notice","仅打开手机端面板，未确认执行结果。请等待用户核对，不要重复请求。"));
            }catch(Exception e){reply(id,"error",error(e));}
            return;
        }
        if ("termuxPermission".equals(op)) {
            try {
                if(permissionRequest!=-1)throw new IOException("请先完成当前授权");
                if(Termux.status(this).getBoolean("granted"))reply(id,"value",true);
                else {Termux.request(this);permissionRequest=id;}
            }catch(Exception e){reply(id,"error",error(e));}
            return;
        }
        if ("openApp".equals(op)||"share".equals(op)) {
            try {
                Intent action;
                if ("share".equals(op)){
                    String text=q.getString("text");
                    if(text.length()>131072)throw new IOException("内容太长，请选择部分文字");
                    action=Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT,text),"分享文字");
                }else if("termux".equals(q.optString("dest"))){
                    action=getPackageManager().getLaunchIntentForPackage("com.termux");
                    if(action==null)throw new IOException("请先安装 Termux");
                }else if("download".equals(q.optString("dest"))){
                    action=new Intent(Intent.ACTION_VIEW,Uri.parse("https://f-droid.org/packages/com.termux/"));
                }else if("storage".equals(q.optString("dest")) || "termuxStorage".equals(q.optString("dest"))){
                    if(!integrated() || !foreground || !hasWindowFocus() || Build.VERSION.SDK_INT<30)
                        throw new IOException("请在 Android 11 或更高版本的 Mobile 前台打开权限设置");
                    String pkg="storage".equals(q.optString("dest"))?getPackageName():"com.termux";
                    action=new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.fromParts("package",pkg,null));
                    try {startActivity(action);}
                    catch(ActivityNotFoundException e){
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    }
                    reply(id,"value",true);return;
                }else{
                    action=new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package",getPackageName(),null));
                }
                startActivity(action);reply(id,"value",true);
            }catch(Exception e){reply(id,"error",error(e));}
            return;
        }
        if ("copy".equals(op)) {
            try {
                String text=q.optString("text");
                if(text.length()>131072) throw new IOException("内容太长，请分段选择复制");
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("MW",text));
                reply(id,"value",true);
            } catch(Exception e){reply(id,"error",error(e));}
            return;
        }
        if ("import".equals(op)||"export".equals(op)) {
            if(pending!=null){reply(id,"error","请先完成上一个文件选择");return;}
            try {
                boolean read="import".equals(op);
                Intent intent = new Intent(read?Intent.ACTION_OPEN_DOCUMENT:Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType(read?"*/*":"application/octet-stream");
                if(!read) intent.putExtra(Intent.EXTRA_TITLE,new File(q.getString("path")).getName());
                pending=q;
                startActivityForResult(intent,read?11:12);
            } catch(Exception e){pending=null;reply(id,"error",error(e));}
            return;
        }
        AtomicBoolean flag=new AtomicBoolean();
        running.put(id,flag);
        ExecutorService pool=Arrays.asList("init","load","save","profile","forget","sessionCommit").contains(op)?writes:worker;
        pool.execute(()->{
            try {
                if (flag.get()) throw new IOException("已停止");
                Object result=handle(op,q,id,flag);
                reply(id,"value",result);
            } catch(Exception e){reply(id,"error",flag.get()?"已停止":error(e));}
            finally {running.remove(id);}
        });
    }
    @Override public void onRequestPermissionsResult(int code,String[] requested,int[] results){
        super.onRequestPermissionsResult(code,requested,results);
        if(code==Termux.REQUEST_CODE && permissionRequest!=-1){
            reply(permissionRequest,"value",checkSelfPermission(Termux.PERMISSION)==android.content.pm.PackageManager.PERMISSION_GRANTED);
            permissionRequest=-1;
        }
    }

    final File project(JSONObject q) throws Exception {
        String project=q.getString("project");
        if(!project.matches("[A-Za-z0-9_-]{1,64}")) throw new IOException("项目编号无效");
        File base=new File(getFilesDir(),"projects");
        File root=new File(base,project);
        // /data/user/0 and /data/data are aliases on some Android builds.
        // Only trust the system-supplied filesDir. Check every child without following links.
        for(File dir:new File[]{base,root}) {
            dir.mkdir();
            if(!Files.isDirectory(dir.toPath(),LinkOption.NOFOLLOW_LINKS))
                throw new IOException("项目目录不可用");
        }
        return root;
    }
    private Object handle(String op,JSONObject q,int id,AtomicBoolean flag) throws Exception {
        switch(op){
        case "init":
            if(vault==null) vault=new Vault(this);
            return new JSONObject().put("index",vault.get("index")).put("profiles",vault.list())
                    .put("device",Build.MODEL).put("android",Build.VERSION.RELEASE).put("integrated",integrated())
                    .put("version",getPackageManager().getPackageInfo(getPackageName(),0).versionName);
        case "beginTask": case "taskTool": case "endTask":
            if(grants==null)throw new IOException("请使用统一版 MW");
            return grants.run(op,q,flag);
        case "freeze":
            if(!integrated())throw new IOException("请使用统一版 MW");
            return SessionTransport.freeze(q,project(q),this,flag,vault);
        case "sessionCommit":
            if(!integrated())throw new IOException("请使用统一版 MW");
            return new SessionTransport(this,flag).commit(q,project(q),vault);
        case "session":
            if(!integrated())throw new IOException("请使用统一版 MW");
            return new SessionTransport(this,flag).withVault(vault).call(q,q.has("project")?project(q):null);
        case "load": return vault.get("chat:"+q.getString("chatId"));
        case "save": vault.save(q); return true;
        case "profile": return vault.update(q.getJSONObject("profile"));
        case "forget": vault.replace(q.getString("profileId"),null);return vault.list();
        case "call": case "models":{
            JSONObject p="models".equals(op)&&q.has("profile")?
                vault.draft(q.getJSONObject("profile"),true):vault.profile(q.getString("profileId"));
            String secret=(String)p.remove("key");
            if("models".equals(op)) return ModelClient.models(p,secret,flag);
            p.put("effort",q.optString("effort",""));
            return ModelClient.call(p,secret,q.getString("system"),q.getJSONArray("messages"),q.getJSONArray("tools"),flag);
        }
        case "phone": return Handset.info(this);
        case "phoneAccess":
            JSONObject terminal=Termux.status(this);
            return new JSONObject().put("control",integrated() && PhoneControl.connected())
                .put("storageSettings",integrated() && Build.VERSION.SDK_INT>=30)
                .put("termuxInstalled",terminal.getBoolean("installed"))
                .put("termux",terminal.getBoolean("granted"))
                .put("notifications",getSystemService(android.app.NotificationManager.class).areNotificationsEnabled())
                .put("allFiles",Build.VERSION.SDK_INT>=30 && Environment.isExternalStorageManager());
        case "accountStatus": case "accountLogin": {
            String kind=q.getString("kind");
            if(!kind.matches("codex|claude|qoder"))throw new IOException("不支持的账号类型");
            // Dedicated empty working directory, independent of the active project and its files.
            String base="mw-account";
            if("accountLogin".equals(op)){
                PhoneBridge.open(this,base,kind,"login");
                return true;
            }
            return PhoneBridge.call(this,base,"cliStatus",new JSONObject().put("kind",kind),flag,null,null,null);
        }
        case "termuxStatus": return Termux.status(this);
        case "termuxCheck": return Termux.check(this,flag);
        case "installTools": PhoneBridge.install(this,q.getString("kind"));return true;
        case "interactive":
            PhoneBridge.open(this,q.getString("project"),q.getString("kind"),q.getString("action"));
            return true;
        case "image": {
            if(!q.optBoolean("dev"))return ImageAttachment.read(project(q),q.getString("path"));
            File temp=File.createTempFile("photo-",".tmp",getCacheDir());
            try{
                try(OutputStream out=new FileOutputStream(temp)){
                    PhoneBridge.call(this,q.getString("project"),"download",new JSONObject().put("path",q.getString("path"))
                            .put("questionPreview",q.optBoolean("questionPreview")),flag,null,null,out);
                }
                return ImageAttachment.read(getCacheDir(),temp.getName());
            }finally{temp.delete();}
        }
        case "tool": {
            String name=q.getString("name");
            JSONObject args=q.getJSONObject("args");
            if (integrated() && !q.optBoolean("dev") && "shell".equals(name) && !q.optBoolean("manualTerminal"))
                throw new IOException("普通项目命令仅限手动终端。请在开发项目中让模型运行命令。");
            if("phone_status".equals(name))return Handset.info(this).put("ok",true);
            if(q.optBoolean("dev"))
                return PhoneBridge.call(this,q.getString("project"),name,args,flag,s->reply(id,"chunk",s),null,null,
                        (card,deadline)->askCli(id,card,flag,deadline));
            return LocalTools.run(project(q),name,args,flag,s->reply(id,"chunk",s));
        }
        default: throw new IOException("不支持的操作");
        }
    }
    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if(cleanup!=null && cleanup.onActivityResult(code,result,data))return;
        JSONObject q=pending;
        if(q==null || (code!=11 && code!=12)) return;
        pending=null;
        int id=q.optInt("id");
        Uri uri=data==null?null:data.getData();
        if(result!=RESULT_OK || uri==null){reply(id,"value",null);return;}
        if(!"content".equals(uri.getScheme())){reply(id,"error","请选择系统文件提供方的文件");return;}
        worker.execute(()->{
            try {
                File root=q.optBoolean("dev")?null:project(q);
                String path=q.getString("path");
                if(code==11) {
                    String name="import.bin";
                    try(Cursor c=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
                        if(c!=null && c.moveToFirst() && !c.isNull(0)) name=c.getString(0);
                    }
                    if(name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\"))
                        throw new IOException("文件名无效");
                    path=(path.isEmpty()?"":path+"/")+name;
                    if(root==null){
                        try(InputStream in=getContentResolver().openInputStream(uri)){
                            PhoneBridge.call(this,q.getString("project"),"upload",new JSONObject().put("path",path),
                                new AtomicBoolean(),null,in,null);
                        }
                        reply(id,"value",path);return;
                    }
                    File target=LocalTools.resolve(root,path);
                    if(!target.createNewFile()) throw new IOException("同名文件已存在，请改名后导入");
                    try(InputStream in=getContentResolver().openInputStream(uri); OutputStream out=new FileOutputStream(target)){
                        transfer(in,out,128L*1024*1024);
                    } catch(Exception e){target.delete();throw e;}
                } else if(root==null){
                    try(OutputStream out=getContentResolver().openOutputStream(uri,"wt")){
                        PhoneBridge.call(this,q.getString("project"),"download",new JSONObject().put("path",path),
                                new AtomicBoolean(),null,null,out);
                    }
                } else {
                    File source=LocalTools.resolve(root,path);
                    if(!source.isFile()) throw new IOException("无法导出该文件");
                    try(InputStream in=new FileInputStream(source); OutputStream out=getContentResolver().openOutputStream(uri,"wt")){
                        transfer(in,out,Long.MAX_VALUE);
                    }
                }
                reply(id,"value",path);
            } catch(Exception e){reply(id,"error",error(e));}
        });
    }
    private static void transfer(InputStream in,OutputStream out,long left) throws IOException {
        if(in==null || out==null) throw new IOException("文件提供方未响应");
        byte[] buf=new byte[32768]; int n;
        while((n=in.read(buf))!=-1){
            left-=n;
            if(left<0) throw new IOException("单次导入上限 128 MiB");
            out.write(buf,0,n);
        }
    }
}
