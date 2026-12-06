/* Configurações e idiomas compartilhados entre as telas (index e configuracoes).
   Tudo fica em localStorage['teto-cfg']. O renderizador 3D deve ler
   TetoConfig.efetivo() e escutar o evento 'teto-config' para reagir a mudanças. */
(function(){
  var DEF={
    brilho:true,anim:true,medidor:true,
    emocoes:true,falar:true,lembrar:true,
    boot:false,aviso:true,
    idioma:'',       /* 'pt' | 'en' | 'ja' ; vazio = idioma do aparelho */
    resolucao:100,   /* escala de renderização do modelo 3D: 50 | 75 | 100 (%) */
    fps:60,          /* 30 | 60 */
    sombras:true,bordas:true,bloom:true,
    tamanho:100,     /* tamanho da Teto na tela: 50 a 150 (%) */
    economia:false,  /* Otimização: economia total de bateria */
    autoPerformance:true /* Ajuste automático por memória e desempenho medido */
  };
  var cfg={};
  try{cfg=JSON.parse(localStorage.getItem('teto-cfg')||'{}')}catch(e){cfg={}}

  /* ---------- Textos: chave -> [português, inglês, japonês] ---------- */
  var K={
    'doc.set':['Teto — configurações','Teto — settings','Teto — 設定'],
    'doc.home':['Teto — tela inicial','Teto — home','Teto — ホーム'],
    'back':['Voltar','Back','戻る'],
    'set.title':['Configurações','Settings','設定'],
    'tabs.aria':['Abas de configurações','Settings tabs','設定タブ'],
    'tab.visual':['Visual','Visual','表示'],
    'tab.brain':['Cérebro','Brain','頭脳'],
    'tab.system':['Sistema','System','システム'],
    'tab.video':['Vídeo','Video','映像'],
    'tab.opt':['Otimização','Optimize','最適化'],
    'hint':['Toque em uma aba ou deslize para girar','Tap a tab or swipe to spin','タブをタップ、またはスワイプで回転'],
    'k.brilho':['Brilho vermelho','Red glow','赤い輝き'],
    'k.anim':['Animações da tela','Screen animations','画面アニメーション'],
    'k.medidor':['Mostrar medidor de RAM','Show RAM meter','RAMメーターを表示'],
    'k.emocoes':['Emoções pela RAM','Emotions from RAM','RAMによる感情'],
    'k.falar':['Falar sozinha','Talk to herself','ひとりごと'],
    'k.lembrar':['Lembrar de mim','Remember me','私を覚える'],
    'k.boot':['Iniciar com o celular','Start with the phone','スマホ起動時に開始'],
    'k.aviso':['Avisar quando a RAM acabar','Warn when RAM runs out','RAM不足を通知'],
    'k.sombras':['Sombras suaves','Soft shadows','ソフトシャドウ'],
    'k.bordas':['Bordas suavizadas','Smooth edges','エッジを滑らかに'],
    'k.bloom':['Brilho no modelo','Model glow','モデルの発光'],
    'k.economia':['Economia total de bateria','Full battery saving','バッテリー完全節約'],
    'lang.label':['Idioma','Language','言語'],
    'size.label':['Tamanho da Teto','Teto size','Tetoの大きさ'],
    'size.aria':['Tamanho da Teto','Teto size','Tetoの大きさ'],
    'size.hint':['Arraste até ficar do tamanho ideal. Ela muda ao vivo.','Drag until it feels right. It changes live.','ちょうど良い大きさになるまでドラッグ。リアルタイムで変わります。'],
    'res.label':['Resolução do modelo','Model resolution','モデルの解像度'],
    'res.aria':['Resolução do modelo 3D','3D model resolution','3Dモデルの解像度'],
    'res.hint':['Menos pixels = menos RAM e bateria.','Fewer pixels = less RAM and battery.','ピクセルが少ないほどRAMとバッテリーを節約できます。'],
    'fps.label':['Taxa de quadros','Frame rate','フレームレート'],
    'video.lock':['Economia total ativa: o vídeo está no mínimo e os ajustes ficam travados.','Full battery saving is on: video is at minimum and the settings are locked.','完全節約がオン:映像は最低設定で、調整はロックされています。'],
    'eco.note':['Ao ligar, a Teto roda no mínimo: resolução 50%, 30 FPS, sem sombras, bordas suavizadas, brilho e animações, e as medições de consumo ficam mais espaçadas.','When on, Teto runs at the minimum: 50% resolution, 30 FPS, no shadows, edge smoothing, glow or animations, and usage readings are taken less often.','オンにするとTetoは最小構成で動作します。解像度50%、30FPS、影・エッジの滑らか化・発光・アニメーションなし。使用量の計測も間隔が長くなります。'],
    'st.idle':['Pronta quando você estiver','Ready when you are','いつでもどうぞ'],
    'st.on':['Teto está ativa','Teto is active','Tetoは動作中'],
    'start':['Começar','Start','スタート'],
    'stop':['Parar','Stop','停止'],
    'gear':['Configurações','Settings','設定'],
    'cr.title':['Créditos','Credits','クレジット'],
    'name.teto':['Kasane Teto','Kasane Teto','重音テト'],
    'cr.character':['Personagem','Character','キャラクター'],
    'cr.model':['Modelo 3D','3D model','3Dモデル'],
    'cr.soon':['Em breve','Coming soon','近日公開'],
    'cr.dev':['Desenvolvimento','Development','開発'],
    'cr.indie':['Projeto independente','Independent project','個人プロジェクト'],
    'cr.more':['Ver todos os créditos','See all credits','クレジットをすべて見る'],
    'cr.less':['Mostrar menos','Show less','閉じる'],
    'f.char.t':['Personagem — Kasane Teto','Character — Kasane Teto','キャラクター — 重音テト'],
    'f.char.d':['Créditos e titularidade da personagem: inserir a atribuição oficial indicada pelos responsáveis.','Character credits and ownership: add the official attribution given by the rights holders.','キャラクターのクレジットと権利者:権利者が指定する公式の表記を記入してください。'],
    'f.model.t':['Modelo 3D','3D model','3Dモデル'],
    'f.model.d':['Nome do modelo, autor(a), página de origem e licença: a preencher.','Model name, author, source page and license: to be filled in.','モデル名、作者、配布元ページ、ライセンス:未記入。'],
    'f.rig.t':['Rig, cabelo e acessórios','Rig, hair and accessories','リグ、髪、アクセサリー'],
    'f.rig.d':['Autores e fontes dos componentes: a preencher, quando aplicável.','Authors and sources of the components: to be filled in, where applicable.','各パーツの作者と出典:該当する場合は記入してください。'],
    'f.tex.t':['Texturas e materiais','Textures and materials','テクスチャとマテリアル'],
    'f.tex.d':['Autores e fontes dos recursos utilizados: a preencher.','Authors and sources of the assets used: to be filled in.','使用素材の作者と出典:未記入。'],
    'f.voice.t':['Voz e recursos de áudio','Voice and audio assets','音声・オーディオ素材'],
    'f.voice.d':['Biblioteca, banco de voz ou criadores utilizados: a preencher.','Library, voicebank or creators used: to be filled in.','使用したライブラリ、音声ライブラリ、制作者:未記入。'],
    'f.dev.t':['Desenvolvimento','Development','開発'],
    'f.dev.d':['Companion AI — projeto independente. Interface e integração desenvolvidas pelo criador do aplicativo.','Companion AI — independent project. Interface and integration built by the app\u2019s creator.','Companion AI — 個人プロジェクト。UIと連携部分はアプリの制作者が開発しました。'],
    'f.note':['Preencha cada crédito com o nome e o link exigidos pela licença. Não publique atribuições incompletas como se fossem confirmações de autoria.','Fill in each credit with the name and link the license requires. Don\u2019t publish incomplete attributions as if they were confirmed authorship.','各クレジットには、ライセンスで求められる名前とリンクを記入してください。不完全な表記を、作者確認済みのように公開しないでください。'],
    'use.title':['Consumo','Usage','使用状況'],
    'use.bat':['Bateria usada','Battery used','バッテリー消費'],
    'use.net':['Rede','Network','ネットワーク'],
    'ram.title':['RAM atual','Current RAM','現在のRAM'],
    'ram.used':['MB usados pela Teto','MB used by Teto','MB（Teto使用分）'],
    'ram.free':['{n} MB livres','{n} MB free','空き {n} MB'],
    'ram.total':['de {n} MB','of {n} MB','全体 {n} MB'],
    'chip.ok':['Memória tranquila. A Teto usa {p}% do que está em uso.','Memory is fine. Teto uses {p}% of what is in use.','メモリに余裕があります。使用中のうちTetoは{p}%です。'],
    'chip.warn':['Memória no limite. A Teto usa {p}% do que está em uso.','Memory is getting tight. Teto uses {p}% of what is in use.','メモリが逼迫しています。使用中のうちTetoは{p}%です。'],
    'chip.bad':['Pouca memória livre. A Teto usa {p}% do que está em uso.','Low free memory. Teto uses {p}% of what is in use.','空きメモリが少なくなっています。使用中のうちTetoは{p}%です。']
  };
  var IDX={pt:0,en:1,ja:2};

  function get(k){return cfg[k]===undefined?DEF[k]:cfg[k]}
  function lang(){
    var l=cfg.idioma;
    if(!(l in IDX)){var n=String(navigator.language||'pt').slice(0,2).toLowerCase();l=(n in IDX)?n:'pt'}
    return l;
  }
  function t(k,v){
    var a=K[k], s=a?(a[IDX[lang()]]||a[0]):k;
    if(v)for(var x in v)s=s.split('{'+x+'}').join(v[x]);
    return s;
  }
  function traduz(){
    if(!document.body)return;
    var l=lang(), de=document.documentElement;
    de.lang={pt:'pt-BR',en:'en',ja:'ja'}[l];
    if(de.dataset.titulo)document.title=t(de.dataset.titulo);
    document.querySelectorAll('[data-i18n]').forEach(function(el){el.textContent=t(el.dataset.i18n)});
    document.querySelectorAll('[data-i18n-aria]').forEach(function(el){el.setAttribute('aria-label',t(el.dataset.i18nAria))});
  }

  function set(k,v){
    cfg[k]=v;
    try{localStorage.setItem('teto-cfg',JSON.stringify(cfg))}catch(e){}
    apply();
  }
  /* Valores realmente usados: a economia total força tudo para o mínimo. */
  function efetivo(){
    var e={};
    for(var k in DEF)e[k]=get(k);
    e.idioma=lang();
    if(e.economia){
      e.resolucao=50;e.fps=30;
      e.sombras=false;e.bordas=false;e.bloom=false;
      e.brilho=false;e.anim=false;
    }
    return e;
  }
  function apply(){
    var e=efetivo(), c=document.documentElement.classList;
    c.toggle('sem-anim',!e.anim);
    c.toggle('sem-brilho',!e.brilho);
    traduz();
    if(window.TetoNative&&TetoNative.setEconomia){try{TetoNative.setEconomia(!!e.economia)}catch(_){}}
    if(window.TetoNative&&TetoNative.applyConfig){try{TetoNative.applyConfig(JSON.stringify(e))}catch(_){}}
    try{window.dispatchEvent(new CustomEvent('teto-config',{detail:e}))}catch(_){}
  }
  window.TetoConfig={DEF:DEF,K:K,get:get,set:set,efetivo:efetivo,apply:apply,t:t,lang:lang,traduz:traduz};
  document.addEventListener('DOMContentLoaded',traduz);
  apply();
})();
/* FIM teto-config.js */

               
