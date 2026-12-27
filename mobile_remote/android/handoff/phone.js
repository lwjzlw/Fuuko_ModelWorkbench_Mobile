(function(op,payload){
  'use strict';
  if(op!=='open'||window!==window.top||location.href!=='https://appassets.androidplatform.net/index.html'||
      !window.mobileTransfer||!document.getElementById('shade')?.hidden)
    return {ok:false,error:'请先打开 Mobile 并关闭弹窗'};
  return window.mobileTransfer(payload);
})
