'use strict';
const taskTools=new Set(['screen','shell','termux_script','phone_status','write_file','mkdir','add_todo','remember','qq_scan','qq_review']);
const qqPackage='com.tencent.mobileqq';
function taskScope(job){
  return {project:job.p.id,thread:job.t.id};
}
async function grantOnce(job,name,target){
  if(job.grant)return job.grant;
  const {p,t}=job,model=profile(t.provider);
  const label=job.local?'仅本机核对，不发送给模型':p.name+' · '+model.name+' · '+model.model+'\n'+job.label.slice(0,80);
  job.status='等待本次任务授权';if(!job.local)refresh(job);
  job.grant={denied:true};
  const result=await rpc('beginTask',{...taskScope(job),label,name,target:target||qqPackage,local:!!job.local},job);
  job.grant=result;
  if(job.stopped)await endGrant(job);
  return result;
}
async function endGrant(job){
  if(job.grant?.task){
    const task=job.grant.task;job.grant={denied:true};
    await rpc('endTask',{task}).catch(()=>{});
  }
}
async function taskAction(job,name,args,item){
  if(/[\u061c\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]/u.test(JSON.stringify(args)))
    return {ok:false,error:'参数包含不可见格式字符'};
  const target=name==='screen'?args.package:undefined;
  if(name==='screen'&&typeof args.action!=='string')return {ok:false,error:'请指定屏幕动作'};
  if(name==='shell'&&typeof args.command!=='string')return {ok:false,error:'请指定命令'};
  const grant=await grantOnce(job,name,target);
  checkJob(job);
  const outside=(name==='screen'&&(!grant.target||target&&grant.target!==target))||
    ((name==='qq_scan'||name==='qq_review')&&!grant.scan)||
    (['write_file','mkdir','remember','add_todo'].includes(name)&&!grant.write)||
    ((name==='termux_script'||name==='shell'&&job.p.dev)&&!grant.termux);
  if(!grant?.task||outside)
    return {ok:false,denied:true,error:'本轮未获该范围授权，不可绕过或重复请求'};
  const parameters={...args};
  if(name==='screen')delete parameters.package;
  if(item){
    Object.assign(item,{approvedAt:Date.now(),unknown:true,text:'等待执行回执，请勿重复执行。'});
    job.c.items.push(item);
    job.status='正在'+names[name]+' · 按任务授权';refresh(job);
    await persist(job.c);checkJob(job);
  }
  const result=await rpc('taskTool',{...taskScope(job),task:grant.task,name,args:parameters},job);
  if(result.ok&&(name==='remember'||name==='add_todo')){
    if(typeof args.text!=='string'||!args.text.trim()||args.text.length>2000)return {ok:false,error:'需提供 1 至 2000 字符'};
    if(name==='remember')job.p.notes=(job.p.notes+'\n'+args.text).trim();
    else job.p.tasks.unshift({text:args.text.trim(),done:false});
    await persist();
  }
  return result;
}

async function localQqScan(){
  const job={t:thread(),p:project(),local:true};
  const stop=btn('停止扫描',()=>{stopJob(job);close(true)},'secondary block');
  modal('QQ 深度清理',hint('自动检查可见的 QQ 目录，按大小和完整 SHA-256 识别相同文件。只读分析，不调用模型。'),stop);
  dismiss=()=>{stopJob(job);return true};
  try{
    const r=await taskAction(job,'qq_scan',{});
    if(job.stopped)return;
    if(!r.ok)throw Error(r.error||'未完成扫描');
    const rows=Object.entries(r.byType).sort((a,b)=>b[1].bytes-a[1].bytes).map(([label,v])=>
      group('spread',el('span','',label+' · '+v.files),el('b','',size(v.bytes))));
    const review=btn('核对重复文件和清理清单',async()=>{
      review.disabled=true;
      try{
        const receipt=await taskAction(job,'qq_review',{scanId:r.scanId});
        modal('QQ 清理回执',hint(receipt.notice||receipt.error||'操作已结束'),el('pre','',JSON.stringify(receipt,null,2)),
          btn('重新扫描',localQqScan,'primary block'));
      }finally{await endGrant(job)}
    },'primary block');
    modal('QQ · '+size(r.total.bytes),hint(r.visibleRoots+' 个可见目录 · '+r.total.files+' 个文件'),...rows,
      hint(r.duplicateGroups+' 组相同内容，多余副本 '+size(r.duplicateExtraCopies.bytes)+'。原件和收件均受保护。'),
      el('b','','可复核缓存 '+r.review.files+' 项 · '+size(r.review.bytes)),review,
      hint('5 分钟内可核对清单。超时后请重新扫描。'),
      hint('完整哈希 '+r.sha256Files+' 项 · 跳过哈希 '+r.hashSkipped+' 项 · 无法读取 '+r.unreadable+(r.truncated?' · 已到扫描上限':'')),
      ...r.roots.map(x=>hint(x.root+' · '+(x.state==='visible'?size(x.bytes):x.state==='partial'?'部分可见':'未找到或系统隐藏'))),
      hint(r.notice),btn('重新扫描',async()=>{await endGrant(job);return localQqScan()},'secondary block'));
    dismiss=()=>{endGrant(job);return true};
  }catch(e){await endGrant(job);if(!job.stopped){close(true);toast(e.message)}}
}
