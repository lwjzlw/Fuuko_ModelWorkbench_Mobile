(function(op){
  'use strict';
  if(op!=='source'||window!==window.top||location.origin!=='__MW_BOUND_ORIGIN__'||
    !['/mw/','/mw/index.html'].includes(location.pathname)||typeof window.mwSessionSource!=='function')
    return {ok:false,error:'请连接电脑并更新 Workstation 界面'};
  return window.mwSessionSource();
})
