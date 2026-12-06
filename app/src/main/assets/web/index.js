(function(){
  var on=false, base=[8,14,3], timer, modelInstalled=false, installing=false;
  var start=document.getElementById('start'), label=document.getElementById('startLabel'), status=document.getElementById('status');
  function toast(t){var el=document.getElementById('toast');el.textContent=t;el.classList.add('on');clearTimeout(toast.h);toast.h=setTimeout(function(){el.classList.remove('on')},1600)}
  var real=false, last=null, T=TetoConfig.t;
  function $(id){return document.getElementById(id)}
  /* s = {ramTeto, ramLivre, ramTotal (MB), cpu, bateria, rede (%)} */
  function show(s){
    last=s;
    $('ram').textContent=Math.round(s.ramTeto);
    $('ramFree').textContent=T('ram.free',{n:Math.round(s.ramLivre)});
    $('ramTotal').textContent=T('ram.total',{n:Math.round(s.ramTotal)});
    var usada=Math.max(1,s.ramTotal-s.ramLivre);
    var p=Math.round(Math.min(100,s.ramTeto/usada*100));
    $('f3').style.width=p+'%';
    var livrePct=s.ramTotal>0?s.ramLivre/s.ramTotal*100:100;
    var nivel=livrePct<10?'bad':(livrePct<20?'warn':'ok');
    $('chip').className='chip'+(nivel==='ok'?'':' '+nivel);
    $('chip').textContent=T('chip.'+nivel,{p:p});
    bar(0,s.cpu); bar(1,s.bateria); bar(2,s.rede);
  }
  function bar(i,v){
    v=Math.max(0,Math.min(100,v||0));
    $('v'+i).textContent=Math.round(v)+'%';
    $('f'+i).style.width=v+'%';
  }

  TetoConfig.K['toast.perm']=['Permita \"Aparecer sobre outros apps\" e volte ao Teto.','Allow \"Display over other apps\", then come back to Teto.','「他のアプリの上に表示」を許可してからTetoに戻ってください。'];
  TetoConfig.K['chip.wait']=['Medindo a memória…','Measuring memory…','メモリを測定中…'];

  function modelSizeText(){
    try{
      if(window.TetoNative&&TetoNative.modelSizeBytes){
        var b=Number(TetoNative.modelSizeBytes());
        if(b>0)return ' ('+(b/1048576).toFixed(1)+' MB)';
      }
    }catch(e){}
    return '';
  }

  function refresh(){
    start.setAttribute('aria-pressed',on?'true':'false');
    label.textContent=on?T('stop'):(installing?'Instalando…':(modelInstalled?'Ativar Teto':T('start')));
    status.textContent=on?T('st.on'):(modelInstalled?'Modelo instalado'+modelSizeText():'Pronta quando você estiver')+' · v4';
    var ram=document.querySelector('.ram');
    if(ram)ram.style.display=TetoConfig.efetivo().medidor?'':'none';
    if(last)show(last); else $('chip').textContent=T('chip.wait');
  }
  function setActive(v,silent){
    on=!!v;
    if(!silent&&window.TetoNative&&TetoNative.setAtiva){try{TetoNative.setAtiva(on)}catch(e){}}
    refresh();
  }

  /* Chamado pelo Kotlin a cada segundo (1s normal, 5s na economia) */
  window.TetoStats={update:function(s){real=true;show(s)}};
  function setModelInstalled(v){
    modelInstalled=!!v;
    if(modelInstalled){
      installing=false;
      $('installProgress').classList.remove('visible');
      $('installProgressFill').style.width='100%';
      $('installProgressLabel').textContent='Modelo instalado com sucesso.';
    }
    refresh();
  }
  window.TetoModelSetInstalled=setModelInstalled;
  window.TetoModelInstallProgress=function(percent,done,message,isError){
    var panel=$('installProgress'), fill=$('installProgressFill'), text=$('installProgressLabel');
    if(isError){
      installing=false;
      panel.classList.remove('visible');
      status.textContent='Falha na instalação';
      toast(message||'Não foi possível instalar o modelo.');
      label.textContent='Tentar novamente';
      return;
    }
    if(done){
      setModelInstalled(true);
      text.textContent='Modelo instalado com sucesso.';
      return;
    }
    installing=true;
    panel.classList.add('visible');
    fill.style.width=Math.max(0,Math.min(100,percent||0))+'%';
    text.textContent=message||'Instalando modelo…';
    refresh();
  };
  /* Chamado pelo Kotlin quando o estado do overlay muda */
  window.TetoHomeSetActive=function(v){if(!!v!==on)setActive(v)};

  function syncNative(){
    if(window.TetoNative&&TetoNative.isModelInstalled){
      try{setModelInstalled(!!TetoNative.isModelInstalled())}catch(e){}
    }
    if(window.TetoNative&&TetoNative.overlayIsActive){
      try{var a=!!TetoNative.overlayIsActive(); if(a!==on)setActive(a)}catch(e){}
    }
  }

  start.addEventListener('click',function(){
    if(installing)return;
    if(!modelInstalled){
      if(!window.TetoNative||!TetoNative.installModel){
        toast('A instalação do modelo só funciona no aplicativo Android.');
        return;
      }
      try{
        var installResult=TetoNative.installModel();
        if(installResult==='installed')setModelInstalled(true);
        else if(installResult==='installing'){
          installing=true;
          $('installProgress').classList.add('visible');
          $('installProgressLabel').textContent='Conectando à Release…';
          refresh();
        }else toast('Não foi possível iniciar a instalação.');
      }catch(e){toast('Erro ao iniciar a instalação: '+e.message)}
      return;
    }
    if(window.TetoNative&&TetoNative.toggleOverlay){
      var r;
      try{r=TetoNative.toggleOverlay()}catch(e){r=''}
      if(r==='started')setActive(true);
      else if(r==='stopped')setActive(false);
      else if(r==='permission')toast(T('toast.perm'));
      else if(r==='model_missing'){modelInstalled=false;refresh();toast('Modelo não instalado. Toque em Começar para tentar novamente.')}
    }else{
      toast('O overlay só funciona no aplicativo Android.');
    }
  });

  $('gear').addEventListener('click',function(){location.href='configuracoes.html'});

  var cb=$('creditsBtn');
  cb.addEventListener('click',function(){
    var open=$('creditsFull').hidden;
    $('creditsFull').hidden=!open;
    $('creditsBrief').hidden=open;
    cb.setAttribute('aria-expanded',open?'true':'false');
    cb.textContent=T(open?'cr.less':'cr.more');
  });

  window.addEventListener('teto-config',function(){
    refresh();
    cb.textContent=T($('creditsFull').hidden?'cr.more':'cr.less');
  });
  window.addEventListener('pageshow',syncNative);

  /* Sem o app Android (navegador): números simulados só para ver o layout */
  timer=setInterval(function(){
    if(real||window.TetoNative)return;
    show({ramTeto:140+Math.random()*20,ramLivre:2400,ramTotal:6000,
          cpu:base[0]+Math.random()*4,bateria:base[1]/10,rede:base[2]+Math.random()*2});
  },1000);

  /* Deslizar para a esquerda -> abre as configurações */
  var tx=0,ty=0,tt=0;
  document.addEventListener('touchstart',function(e){
    var t=e.touches[0]; tx=t.clientX; ty=t.clientY; tt=Date.now();
  },{passive:true});
  document.addEventListener('touchend',function(e){
    var t=e.changedTouches[0], dx=t.clientX-tx, dy=t.clientY-ty;
    if(Date.now()-tt<900&&dx<-70&&Math.abs(dx)>Math.abs(dy)*1.5)location.href='configuracoes.html';
  },{passive:true});

  refresh();
  syncNative();
})();
/* FIM index.js */
      
