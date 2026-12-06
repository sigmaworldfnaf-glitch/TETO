(function(){
  function $(id){return document.getElementById(id)}
  var C=TetoConfig, T=C.t;
  var book=$('book'), drum=$('drum'), pages=drum.querySelectorAll('.page');
  var N=pages.length, STEP=360/N, ang=0, R=0;
  var NOMES=['tab.visual','tab.brain','tab.system','tab.video','tab.opt'];

  function idx(){return ((Math.round(ang/STEP)%N)+N)%N}

  function layout(){
    var w=book.clientWidth||300;
    R=(w/2)/Math.tan(Math.PI/N);
    for(var i=0;i<N;i++)pages[i].style.transform='rotateY('+(i*STEP)+'deg) translateZ('+R+'px)';
    draw();
  }
  function draw(){drum.style.transform='translateZ('+(-R)+'px) rotateY('+(-ang)+'deg)'}
  function marcaAba(){
    var i=idx();
    document.querySelectorAll('.tab').forEach(function(b){
      b.setAttribute('aria-selected',String(+b.dataset.tab===i));
    });
    $('title').textContent=T(NOMES[i]);
  }
  function snapTo(i){
    /* caminho mais curto até a página i */
    var alvo=i*STEP, base=Math.round(ang/360)*360, melhor=base+alvo, d=1e9;
    for(var k=-1;k<=1;k++){
      var c=base+alvo+k*360;
      if(Math.abs(c-ang)<d){d=Math.abs(c-ang);melhor=c}
    }
    book.classList.add('snap');
    ang=melhor; draw(); marcaAba();
    clearTimeout(snapTo.h);
    snapTo.h=setTimeout(function(){book.classList.remove('snap')},950);
  }

  /* abas */
  document.querySelectorAll('.tab').forEach(function(b){
    b.addEventListener('click',function(){snapTo(+b.dataset.tab)});
  });

  /* segurar e arrastar: o tambor acompanha o dedo, em qualquer direção */
  var down=false, moved=false, sx=0, lastX=0, lastY=0, pid=null, startAng=0, t0=0;
  var K=(180/Math.PI)*1.2;               /* graus por pixel (1:1 com leve reforço) */
  book.addEventListener('pointerdown',function(e){
    /* o controle de tamanho cuida do próprio arrasto: não gira o tambor */
    if(e.target.closest&&e.target.closest('input[type=range]'))return;
    down=true; moved=false; sx=lastX=e.clientX; lastY=e.clientY; pid=e.pointerId;
    startAng=ang; t0=Date.now();
  });
  book.addEventListener('pointermove',function(e){
    if(!down)return;
    var dx=e.clientX-lastX, dy=e.clientY-lastY;
    if(!moved){
      if(Math.abs(e.clientX-sx)<4&&Math.abs(dy)<4)return;   /* ainda é um toque */
      moved=true; book.classList.remove('snap');
      try{book.setPointerCapture(pid)}catch(_){}
    }
    ang-=dx*K/R;                         /* gira junto com o dedo */
    pages[idx()].scrollTop-=dy;          /* e rola a página se ela for comprida */
    lastX=e.clientX; lastY=e.clientY;
    draw(); marcaAba();
  });
  function solta(){
    if(!down)return; down=false;
    if(!moved)return;
    /* ao soltar, encaixa na página mais próxima; um empurrão rápido avança uma */
    var dxTot=lastX-sx, vel=dxTot/Math.max(1,Date.now()-t0);
    var base=Math.round(startAng/STEP), alvo=Math.round(ang/STEP);
    if(alvo===base){
      if(dxTot<-30||(vel<-0.35&&dxTot<-12))alvo=base+1;
      else if(dxTot>30||(vel>0.35&&dxTot>12))alvo=base-1;
    }
    snapTo(((alvo%N)+N)%N);
  }
  book.addEventListener('pointerup',solta);
  book.addEventListener('pointercancel',solta);
  /* depois de arrastar, não deixa o clique ligar/desligar um interruptor */
  book.addEventListener('click',function(e){
    if(moved){e.stopPropagation();e.preventDefault();moved=false}
  },true);

  /* interruptores */
  document.querySelectorAll('.sw[data-k]').forEach(function(b){
    b.addEventListener('click',function(){
      var k=b.dataset.k; C.set(k,!C.efetivo()[k]);
    });
  });
  /* seletores (idioma, resolução, fps) */
  document.querySelectorAll('[data-seg]').forEach(function(b){
    b.addEventListener('click',function(){
      var k=b.dataset.seg, v=b.dataset.v;
      C.set(k,k==='idioma'?v:Number(v));
    });
  });

  /* tamanho da Teto: o botão atualiza ao vivo enquanto arrasta */
  var sz=$('size'), szVal=$('sizeVal'), szT=0, szPend=null, szDrag=false;
  function szPaint(v){szVal.textContent=v+'%'; sz.style.setProperty('--p',((v-50)/100*100)+'%')}
  sz.addEventListener('pointerdown',function(){szDrag=true});
  ['pointerup','pointercancel'].forEach(function(n){sz.addEventListener(n,function(){szDrag=false})});
  sz.addEventListener('input',function(){
    var v=Number(sz.value); szPaint(v);
    var now=Date.now();
    clearTimeout(szPend);
    if(now-szT>=80){szT=now;C.set('tamanho',v)}
    else szPend=setTimeout(function(){szT=Date.now();C.set('tamanho',v)},80);
  });
  sz.addEventListener('change',function(){clearTimeout(szPend);C.set('tamanho',Number(sz.value))});

  function render(){
    var e=C.efetivo();
    document.querySelectorAll('.sw[data-k]').forEach(function(b){
      b.setAttribute('aria-checked',String(!!e[b.dataset.k]));
    });
    document.querySelectorAll('[data-seg]').forEach(function(b){
      b.setAttribute('aria-checked',String(String(e[b.dataset.seg])===b.dataset.v));
    });
    document.querySelectorAll('[data-eco]').forEach(function(el){el.classList.toggle('locked',!!e.economia)});
    $('videoLock').hidden=!e.economia;
    if(!szDrag){var tv=Number(e.tamanho)||100; sz.value=tv; szPaint(tv)}
    $('card').classList.toggle('glow',!!e.brilho);
    marcaAba();
  }
  window.addEventListener('teto-config',render);

  $('back').addEventListener('click',function(){
    if(history.length>1)history.back(); else location.href='index.html';
  });

  /* Deslizar para a direita (fora do tambor) -> volta para a tela inicial */
  var tx=0,ty=0,tt=0,dentro=false;
  document.addEventListener('touchstart',function(e){
    var t=e.touches[0]; tx=t.clientX; ty=t.clientY; tt=Date.now();
    dentro=!!(e.target.closest&&e.target.closest('#book'));
  },{passive:true});
  document.addEventListener('touchend',function(e){
    if(dentro)return;
    var t=e.changedTouches[0], dx=t.clientX-tx, dy=t.clientY-ty;
    if(Date.now()-tt<900&&dx>70&&Math.abs(dx)>Math.abs(dy)*1.5)$('back').click();
  },{passive:true});

  window.addEventListener('resize',layout);
  layout(); render();
})();
/* FIM configuracoes.js */
                        
