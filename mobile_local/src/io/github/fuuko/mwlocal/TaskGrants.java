package io.github.fuuko.mwlocal;

import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.os.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/** In-memory, single-turn capabilities. The model supplies arguments, never the capability. */
final class TaskGrants {
    private final MainActivity host;
    private final QqCleanup qq;
    private final Map<String,Grant> tasks=new ConcurrentHashMap<>();
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final AtomicBoolean asking=new AtomicBoolean();
    private volatile boolean destroyed;
    private static final class Grant {
        final String id=UUID.randomUUID().toString(), project, thread, target;
        final boolean dev, pictures, files, scan, termux, local;
        final long end=SystemClock.elapsedRealtime()+15*60_000L;
        volatile AtomicBoolean active;
        int remaining=80;
        Grant(JSONObject q,String pkg,boolean capture,boolean edit,boolean inventory,boolean shell)throws Exception{
            project=q.getString("project");thread=q.getString("thread");dev=q.optBoolean("dev");local=q.optBoolean("local");
            target=pkg;pictures=capture;files=edit;scan=inventory;termux=shell;
        }
        boolean permits(String name){
            if(local)return scan&&(name.equals("qq_scan")||name.equals("qq_review"));
            switch(name){
            case "screen":return !target.isEmpty();
            case "qq_scan":case "qq_review":return scan;
            case "write_file":case "mkdir":case "remember":case "add_todo":return files;
            case "shell":return !dev||termux;
            case "termux_script":return termux;
            case "phone_status":return true;
            default:return false;
            }
        }
    }

    TaskGrants(MainActivity a){host=a;qq=new QqCleanup(a);}
    private boolean available(){return !destroyed&&!host.isFinishing()&&host.hasWindowFocus()&&
            !host.getSystemService(KeyguardManager.class).isDeviceLocked();}
    private CheckBox option(LinearLayout list,String text,boolean checked){
        CheckBox c=new CheckBox(host);c.setText(text);c.setChecked(checked);list.addView(c);return c;
    }
    private void prompt(JSONObject q,CompletableFuture<Grant> answer,AtomicBoolean cancel)throws Exception{
        if(cancel.get()||answer.isDone()||!available())throw new IOException("请在 Mobile 前台授权");
        String first=q.getString("name");
        String pkg=q.optString("target","com.tencent.mobileqq");
        if(!ScreenPolicy.target(pkg,host.getPackageName()))throw new IOException("不支持对目标应用进行操控");
        boolean local=q.optBoolean("local");
        boolean shell=first.equals("termux_script")||first.equals("shell")&&q.optBoolean("dev");
        boolean inventory=first.startsWith("qq_");
        boolean screen=first.equals("screen");
        boolean edit=Arrays.asList("write_file","mkdir","remember","add_todo").contains(first);
        LinearLayout list=new LinearLayout(host);list.setOrientation(LinearLayout.VERTICAL);
        int pad=(int)(18*host.getResources().getDisplayMetrics().density);
        list.setPadding(pad,0,pad,0);
        TextView text=new TextView(host);
        if(local)text.setText("仅在手机上分析 QQ，清理另核对清单。不调用模型。");
        else text.setText(q.getString("label")+"\n首项工具 · "+first+"\n本轮最多 15 分钟、80 项操作。状态和执行结果会交给所选模型。停止或结束本轮即撤销。"+
                     (q.optBoolean("dev")?"":"\n允许在本机项目运行只读命令脚本。"));
        list.addView(text);
        CheckBox write=option(list,"修改当前项目的文件、记忆和待办",edit);
        CheckBox files=option(list,local?"只读扫描，清理时另行确认":"扫描 QQ、回传统计。清理另核对清单",inventory);
        CheckBox inspect=option(list,"读取并连续操控 "+pkg+(ScreenPolicy.isQQ(pkg)?"（仅导航和存储）":"（可输入文字）"),screen);
        CheckBox capture=option(list,"允许把目标窗口截图交给本次模型",false);
        CheckBox commands=option(list,"允许 Termux 执行任意 Bash / Python，可联网并访问其账号和所有获准文件。工作目录不能隔离权限。",false);
        capture.setEnabled(screen&&Build.VERSION.SDK_INT>=34);
        inspect.setOnCheckedChangeListener((b,on)->{capture.setEnabled(on&&Build.VERSION.SDK_INT>=34);if(!on)capture.setChecked(false);});
        // Arbitrary commands and a device-cleaning or screen task are mutually exclusive.
        commands.setEnabled(!inventory&&!screen);
        commands.setOnCheckedChangeListener((b,on)->{
            if(on){inspect.setChecked(false);files.setChecked(false);}
            files.setEnabled(!on);inspect.setEnabled(!on);
        });
        if(shell){files.setEnabled(false);inspect.setEnabled(false);}
        if(local)for(CheckBox option:new CheckBox[]{write,inspect,capture,commands})option.setVisibility(android.view.View.GONE);
        ScrollView scroll=new ScrollView(host);scroll.addView(list);
        AlertDialog d=new AlertDialog.Builder(host).setTitle("允许执行本次任务？").setView(scroll)
            .setNegativeButton("拒绝",(dlg,w)->answer.complete(null))
            .setOnCancelListener(dlg->answer.complete(null))
            .setPositiveButton("按勾选范围允许",(dlg,w)->{
                try{
                    if(cancel.get()||destroyed||host.getSystemService(KeyguardManager.class).isDeviceLocked()){answer.complete(null);return;}
                    Grant g=new Grant(q,inspect.isChecked()?pkg:"",capture.isChecked(),write.isChecked(),files.isChecked(),commands.isChecked());
                    answer.complete(g.permits(first)?g:null);
                }catch(Exception e){answer.completeExceptionally(e);}
            }).show();
        d.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        d.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
        answer.whenComplete((r,e)->ui.post(()->{if(d.isShowing())d.dismiss();}));
    }
    private JSONObject begin(JSONObject q,AtomicBoolean cancel)throws Exception{
        if(!asking.compareAndSet(false,true))throw new IOException("请先完成另一个任务的授权");
        CompletableFuture<Grant> answer=new CompletableFuture<>();
        try{
            ui.post(()->{try{prompt(q,answer,cancel);}catch(Exception e){answer.completeExceptionally(e);}});
            long deadline=SystemClock.elapsedRealtime()+120000;
            while(!answer.isDone()&&!cancel.get()&&!destroyed&&SystemClock.elapsedRealtime()<deadline){
                try{answer.get(200,TimeUnit.MILLISECONDS);}catch(TimeoutException wait){}
            }
            Grant g=answer.getNow(null);
            if(g==null||cancel.get()||destroyed)return new JSONObject().put("denied",true);
            tasks.put(g.id,g);
            ui.postDelayed(()->revoke(g.id),15*60_000L);
            return new JSONObject().put("task",g.id).put("target",g.target).put("capture",g.pictures)
                .put("write",g.files).put("scan",g.scan).put("termux",g.termux);
        }finally{answer.complete(null);asking.set(false);}
    }
    void revoke(String id){
        Grant g=tasks.remove(id);
        if(g==null)return;
        synchronized(g){if(g.active!=null)g.active.set(true);}
        PhoneControl.endTask(id);qq.revoke(id);
    }
    void destroy(){
        destroyed=true;
        for(String id:tasks.keySet())revoke(id);
        qq.destroy();ui.removeCallbacksAndMessages(null);
    }
    JSONObject run(String op,JSONObject q,AtomicBoolean stop)throws Exception{
        if("beginTask".equals(op))return begin(q,stop);
        String id=q.getString("task");
        if("endTask".equals(op)){revoke(id);return new JSONObject().put("ok",true);}
        Grant g=tasks.get(id);
        String name=q.getString("name");
        JSONObject args=q.getJSONObject("args");
        if(g==null||!g.project.equals(q.getString("project"))||g.dev!=q.optBoolean("dev")||
           !g.thread.equals(q.getString("thread"))||!g.permits(name))
            throw new IOException("此任务未授权该能力，请勿换工具重试");
        synchronized(g){
            if(g.active!=null||tasks.get(id)!=g||g.remaining--<=0||SystemClock.elapsedRealtime()>=g.end||
               host.getSystemService(KeyguardManager.class).isDeviceLocked())throw new IOException("任务已暂停或授权到期");
            g.active=stop;
        }
        try{
            switch(name){
                case "screen":return PhoneControl.runTask(id,g.target,g.end,g.pictures,args,stop);
                case "qq_scan":case "qq_review":
                    if(name.equals("qq_review")&&!available())throw new IOException("请用 return_mw 回到 Mobile 后再核对清单");
                    return qq.call(id,name,args,stop);
                case "remember":case "add_todo":return new JSONObject().put("ok",true);
                case "phone_status":return Handset.info(host).put("ok",true);
                case "termux_script":{
                    String code=args.getString("script"),lang=args.getString("language");
                    if(code.isEmpty()||code.length()>64000||!lang.matches("bash|python"))throw new IOException("脚本类型或长度无效");
                    String cmd=(lang.equals("python")?"python -I -c ":"bash --noprofile --norc -c ")+"'"+code.replace("'","'\\''")+"'";
                    args=new JSONObject().put("command",cmd).put("timeout",args.optInt("timeout",90));name="shell";break;
                }
                case "shell":
                    if(!g.dev)return ProjectCommands.run(host.project(q),args,stop);
                    args.remove("includeDevice");break;
                default:break;
            }
            if(g.dev||name.equals("shell"))
                return PhoneBridge.call(host,g.project,name,args,stop,null,null,null);
            return LocalTools.run(host.project(q),name,args,stop,null);
        }finally{synchronized(g){g.active=null;}}
    }
}
