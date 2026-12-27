'use strict';
// These functions are deliberately independent of the send/retry path. The native side reads
// file bytes, computes the package ID and uses the already paired HTTPS connection.
function mobilePacket(t,c) {
  if(t.archived||jobs.has(t.id)||t.pendingAnswer)throw Error('请先结束任务并核对待答问题');
  const warning=draftSourceIssue(t);if(warning)throw Error(warning);
  const main=profile(t.provider),review=profile(t.reviewer);
  const settings=t.originalSettings&&!t.settingsChanged?t.originalSettings:{provider:t.cli||main?.name||t.originalSettings?.provider||'',
    model:t.cliModel||main?.model||t.originalSettings?.model||'',effort:t.effort||'',
    mode:t.mode,cli:t.cli||'',reviewer:review?.name||'',reviewerModel:review?.model||''};
  const files=[],ids=new Map();
  function ref(path,snapshot){
    const key=JSON.stringify([path,snapshot||'']);
    if(!ids.has(key)){
      const id='f'+files.length;
      ids.set(key,id);
      files.push({id,path,...(snapshot?{snapshot}:{}),name:path.split('/').pop()});
    }
    return ids.get(key);
  }
  const items=c.items.map(x=>{
    const out={...x};
    delete out.attachmentSnapshots;delete out.fromDesktop;delete out.attachmentPaths;delete out.attachment;delete out.attachments;
    const paths=x.attachmentPaths||(x.attachment?[x.attachment]:[]);
    if(paths.length)out.attachments=paths.map((path,i)=>ref(path,x.attachmentSnapshots?.[i]));
    return out;
  });
  if(c.pending)items.push({role:'notice',text:'手机任务曾中断，已保留当时的回执。继续前请核对执行结果，不可自动重试。'});
  const draft={text:t.draft||'',attachments:[t.attached,...(t.extraAttachments||[])].filter(Boolean).map(path=>ref(path)),settings:t.originalDraftSettings&&!t.settingsChanged?t.originalDraftSettings:settings};
  return {version:1,origin:'mobile',source_id:t.id,title:t.title,settings,items,files,draft};
}

function restoreMobile(packet,p) {
  const {id,items,files,settings,draft,title}=packet;
  if(packet.version!==1||packet.origin!=='desktop'||!/^[a-zA-Z0-9_-]{16,128}$/.test(id)||
     !Array.isArray(items)||typeof draft?.text!=='string'||!settings||typeof title!=='string')
    throw Error('不支持的会话包');
  const existing=index.threads.find(x=>x.transferId===id&&x.project===p.id);
  if(existing)return {existing};
  const paths=new Map(files.map(f=>[f.id,f.path]));
  function resolve(ids){return (ids||[]).map(key=>{
    if(!paths.get(key))throw Error('附件不完整，未导入');
    return paths.get(key);
  })}
  const copied=items.map(row=>{
    if(!['assistant','user','notice','tool','children'].includes(row.role)||
       row.role!=='children'&&typeof row.text!=='string')throw Error('会话记录格式不完整');
    if(row.role==='children'&&(!Array.isArray(row.children)||row.children.some(x=>!x||!Array.isArray(x.steps))))throw Error('子任务记录不完整');
    const x={...row,fromDesktop:true},links=resolve(x.attachments);
    delete x.attachment;delete x.attachmentPaths;
    if(links.length){x.attachmentPaths=links;x.attachment=links[0]}
    return x;
  });
  const attachments=resolve(draft.attachments);
  const origin=draft.settings?.model?draft.settings:settings;
  const match=profiles.filter(x=>x.model===origin.model && (x.name===origin.provider||x.id===origin.provider));
  const t={id:uid(),project:p.id,transferId:id,title,fixed:true,time:Date.now(),mode:'chat',
    originalSettings:settings,originalDraftSettings:draft.settings,provider:match.length===1?match[0].id:'',
    effort:origin.effort||'',draft:draft.text,attached:attachments[0],extraAttachments:attachments.slice(1),
    preview:'电脑接续 · '+(origin.model||'待选模型')};
  const c={id:t.id,items:copied};
  snapshotDraft(t,true);
  return {t,c};
}
let movingSession=false;
async function sessionAction(fn){
  if(movingSession)return;
  movingSession=true;
  try{await fn()}finally{movingSession=false}
}
async function receiveMobile(p,source) {
  if(!p||p.dev||!index.projects.includes(p))throw Error('请选择一个普通手机项目');
  toast('正在读取完整会话与附件…');
  const packet=await rpc('session',{action:'receive',project:p.id,source});
  try{
  const {existing,t,c}=restoreMobile(packet,p);
  if(existing){
    if(existing.archived)throw Error('该会话已接收，请到归档中查看');
    p.active=existing.id;index.current=p.id;await persist();go('chat');toast('已打开之前导入的会话，保留本地改动');return;
  }
  // Serialize index saves until the attachment + chat transaction succeeds or rolls back.
  for(const item of index.threads)snapshotDraft(item);
  const next={...index,current:p.id,threads:[t,...index.threads],
    projects:index.projects.map(x=>x===p?{...x,active:t.id}:x)};
  const saving=rpc('sessionCommit',{project:p.id,ticket:packet.ticket,index:next,chat:c});
  sessionSaving=saving;
  try{
    await saving;
    index.threads.unshift(t);p.active=t.id;index.current=p.id;chats.set(t.id,c);
  }finally{sessionSaving=null}
  go('chat');toast('已建接续会话，未发送。请核对来源、工具权限和草稿');
  }finally{await rpc('session',{action:'discard',ticket:packet.ticket}).catch(()=>{})}
}
function transferDialog(t,c,p){
  const packet=mobilePacket(t,c);
  const info=()=>hint(t.title+' · '+packet.items.length+' 条记录 · '+packet.files.length+' 个附件 · '+packet.draft.text.length+' 字草稿');
  async function deliver(stage,destination){
    if(thread()!==t||project()!==p||JSON.stringify(packet)!==JSON.stringify(mobilePacket(t,c)))throw Error('会话已变化，请重新打开迁移');
    toast('正在校验附件并传输…');
    const result=await rpc('session',{action:'send',project:p.id,stage,destination,packet});
    if(!result.ok)throw Error('未确认接收，请保留源会话并重试');
    if(stage)modal('已加密暂存',info(),hint('编号 '+result.id.slice(0,12)+' · 到期 '+date(result.expires*1000)),
      hint('电脑上线后，从目标聊天的菜单领取。请保留配对和源会话。领取成功后移除暂存副本。'));
    else modal(result.duplicate?'之前已接收':'已在电脑建立接续会话',info(),
      hint(result.chat.title+' · '+result.chat.model),hint('打开电脑上的新会话核对草稿。没有触发模型请求。'));
  }
  const online=async()=>{
    const data=await rpc('session',{action:'targets'});
    const projects=data.projects.filter(x=>!x.archived&&(!x.kind||x.kind==='regular'));
    const sources=data.providers.filter(x=>x.configured!==false&&!x.picker_unavailable);
    const dest=select('transferProject',[['','选择目标项目'],...projects.map(x=>[x.id,x.name])]);
    const target=select('transferProvider',[['','选择电脑来源'],...sources.map(x=>[x.id,x.label||x.name||x.id])],
      sources.find(x=>x.name===packet.settings.provider||x.id===packet.settings.provider)?.id);
    const model=input('transferModel','','模型 ID');
    const choices=el('datalist');choices.id='transferModels';model.setAttribute('list',choices.id);
    target.onchange=()=>{
      const s=sources.find(x=>x.id===target.value);
      const models=(s?.models||[]).map(x=>typeof x==='string'?x:x.id).filter(Boolean);
      choices.replaceChildren(...models.map(x=>new Option(x,x)));
      model.value=models.includes(packet.settings.model)?packet.settings.model:s?.model||models[0]||'';
    };
    target.onchange();
    modal('接续到电脑',info(),hint('原模型 '+(packet.settings.model||'默认')+'。保留源会话，在目标项目新建对话。'),
      field('电脑项目',dest),field('使用来源',target),field('使用模型',model),choices,
      btn('确认迁移，不发送',()=>sessionAction(()=>{
        if(!dest.value||!target.value||!model.value.trim())throw Error('请选择电脑项目、来源及模型');
        return deliver(false,{project_id:dest.value,provider:target.value,model:model.value.trim()});
      }),'primary block'));
  };
  modal('完整会话迁移',info(),hint('包含全部对话、工具参数与回执、附件（旧记录和草稿用文件现有内容）、模型设置和草稿。正文或文件可能有隐私。不会迁移 API 密钥配置、任务权限或运行状态。'),
    btn('电脑在线 · 选择接续项目',()=>sessionAction(online),'primary block'),
    btn('电脑离线 · 自建站点暂存',()=>confirmAction('加密暂存 72 小时？','需先在绑定站点启用收件箱。仅上传密文，重置配对后无法领取，过期自动移除。不会发送模型请求。',
      ()=>sessionAction(()=>deliver(true))),'secondary block'),
    hint('从电脑迁入时，请在 Workstation 打开源会话，点「⋯ → 接续到 Mobile」。'));
}
window.mobileTransfer=payload=>{
  try{
    if(!index||movingSession)throw Error('请稍后再试');
    if(!payload.chat_id){
      const t=thread(),c=chats.get(t.id);if(!c||tab!=='chat')throw Error('请先打开手机源会话');
      transferDialog(t,c,project());
    }else{
      const source={chat_id:payload.chat_id};
      if(payload.draft)source.draft=payload.draft;
      const projects=index.projects.filter(x=>!x.dev);
      if(!projects.length)throw Error('请先创建普通手机项目');
      const target=select('mobileDest',projects.map(x=>[x.id,x.name]),project().id);
      modal('接收电脑会话',hint(String(payload.title||'电脑会话')),field('普通项目',target),
        hint('保留原记录。附件写到项目的 MW-imports 文件夹。新会话默认为仅聊天，模型不匹配时请先重选。'),
        btn('确认接收，不发送',()=>sessionAction(()=>receiveMobile(projects.find(x=>x.id===target.value),source)),'primary block'));
    }
    return {ok:true};
  }catch(e){return {ok:false,error:e.message}}
};
