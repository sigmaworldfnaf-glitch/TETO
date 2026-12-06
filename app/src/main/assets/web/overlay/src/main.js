import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { VRMLoaderPlugin, VRMUtils } from '@pixiv/three-vrm';

const stage = document.getElementById('stage');
const message = document.getElementById('message');
const bridge = window.TetoOverlayNative;

const DEFAULTS = {
  resolucao: 100, fps: 60, sombras: true, bordas: true, bloom: true,
  brilho: true, anim: true, economia: false, autoPerformance: true
};

let config = { ...DEFAULTS };
let renderer, scene, camera, vrm, modelRoot, floorShadow;
let lastFrame = 0;
let elapsed = 0;
let pointer = null;
let samples = [];
let rendererAntialias = null;
let animBones = {};
let staticPoseDirty = true;
// Ângulo (rad) para baixar os braços da pose em T. Se no seu modelo os braços
// subirem em vez de descer, troque ARM_SIGN para -1.
const ARM_SIGN = 1;
const ARM_REST = 1.15 * ARM_SIGN;
let keyLight = null;
let motionDirection = 1;
let deviceProfile = { totalRamMb: 4096, cores: 4, lowRam: false };
let runtime = {
  resolucao: 75, fps: 30, sombras: false,
  bordas: false, bloom: false, brilho: true, anim: true
};
let frameCosts = [];
let lastAdaptiveCheck = 0;
let lastAdaptiveChange = 0;
let adaptiveLevel = 1; // 0 econômico, 1 equilibrado, 2 qualidade

function readDeviceProfile() {
  try {
    if (bridge?.getDeviceProfileJson) {
      deviceProfile = {
        ...deviceProfile,
        ...JSON.parse(bridge.getDeviceProfileJson() || '{}')
      };
    }
  } catch (_) {
    // Mantém o perfil conservador.
  }

  // Começa sem limite: as configurações do usuário valem. Só aparelhos
  // marcados como "low RAM" começam num nível mais cauteloso.
  adaptiveLevel = deviceProfile.lowRam ? 1 : 2;
}

function effectiveSettings() {
  if (config.economia) {
    return {
      resolucao: 50,
      fps: 30,
      sombras: false,
      bordas: false,
      bloom: false,
      brilho: false,
      anim: false
    };
  }

  // Os valores escolhidos pelo usuário são sempre a base.
  const user = { ...DEFAULTS, ...config };

  if (!user.autoPerformance) return user;

  // Ajuste automático: apenas REDUZ abaixo do que o usuário escolheu,
  // quando o aparelho mede quadros lentos. Nunca passa do configurado.
  const caps = [
    { resolucao: 55,  fps: 30, sombras: false, bordas: false, bloom: false, brilho: false, anim: true },
    { resolucao: 75,  fps: 30, sombras: false, bordas: false, bloom: false, brilho: true,  anim: true },
    { resolucao: 100, fps: 60, sombras: true,  bordas: true,  bloom: true,  brilho: true,  anim: true }
  ];
  const cap = caps[adaptiveLevel];

  return {
    ...user,
    resolucao: Math.min(Number(user.resolucao), cap.resolucao),
    fps: Math.min(Number(user.fps), cap.fps),
    sombras: !!user.sombras && cap.sombras,
    bordas: !!user.bordas && cap.bordas,
    bloom: !!user.bloom && cap.bloom,
    brilho: !!user.brilho && cap.brilho,
    anim: !!user.anim && cap.anim
  };
}

function applyRuntimeSettings() {
  runtime = effectiveSettings();

  const antialias = !!runtime.bordas;

  if (renderer && rendererAntialias !== antialias) {
    renderer.dispose();
    renderer.domElement.remove();
    renderer = null;
  }

  makeRenderer();

  if (renderer) renderer.shadowMap.enabled = !!runtime.sombras;
  if (keyLight) keyLight.castShadow = !!runtime.sombras;
  if (floorShadow) floorShadow.visible = !!runtime.sombras;

  document.body.classList.toggle(
    'glow',
    !!(runtime.bloom && runtime.brilho)
  );

  resizeRenderer();
}

function adaptPerformance(now, costMs) {
  if (!config.autoPerformance || config.economia) return;

  frameCosts.push(costMs);
  if (frameCosts.length > 90) frameCosts.shift();

  if (now - lastAdaptiveCheck < 4000 || frameCosts.length < 30) return;

  lastAdaptiveCheck = now;

  const average =
    frameCosts.reduce((a, b) => a + b, 0) / frameCosts.length;

  frameCosts.length = 0;

  let next = adaptiveLevel;

  if (average > 28) {
    next = Math.max(0, adaptiveLevel - 1);
  } else if (average > 20 && adaptiveLevel === 2) {
    next = 1;
  } else if (average < 12 && now - lastAdaptiveChange > 15000) {
    next = Math.min(2, adaptiveLevel + 1);
  }

  if (next !== adaptiveLevel) {
    adaptiveLevel = next;
    lastAdaptiveChange = now;
    applyRuntimeSettings();

    console.info(
      '[Teto] Perfil gráfico adaptado:',
      ['econômico', 'equilibrado', 'qualidade'][adaptiveLevel]
    );
  }
}

function showMessage(text, visible = true) {
  message.textContent = text;
  message.classList.toggle('show', visible);
}

function readConfig() {
  try {
    const incoming = JSON.parse(bridge?.getConfigJson?.() || '{}');
    config = { ...DEFAULTS, ...incoming };
  } catch (_) {
    config = { ...DEFAULTS };
  }
}

function makeRenderer() {
  const antialias = !!runtime.bordas;

  if (renderer && rendererAntialias === antialias) return;

  if (renderer) {
    renderer.dispose();
    renderer.domElement.remove();
  }

  rendererAntialias = antialias;

  renderer = new THREE.WebGLRenderer({
    alpha: true,
    antialias,
    powerPreference: 'low-power',
    premultipliedAlpha: false,
    depth: true,
    stencil: false
  });

  renderer.setClearColor(0x000000, 0);
  renderer.outputColorSpace = THREE.SRGBColorSpace;
  renderer.shadowMap.enabled = !!runtime.sombras;
  renderer.shadowMap.type = THREE.PCFSoftShadowMap;
  renderer.domElement.setAttribute('aria-hidden', 'true');

  stage.insertBefore(renderer.domElement, stage.firstChild);
  resizeRenderer();
}

function resizeRenderer() {
  if (!renderer) return;

  const width = Math.max(1, stage.clientWidth);
  const height = Math.max(1, stage.clientHeight);
  const scale = Math.max(
    0.5,
    Math.min(1, Number(runtime.resolucao || 75) / 100)
  );
  const deviceScale = Math.min(window.devicePixelRatio || 1, 2);

  renderer.setPixelRatio(deviceScale * scale);
  renderer.setSize(width, height, false);

  if (camera) {
    camera.aspect = width / height;
    camera.updateProjectionMatrix();
  }
}

function setConfig(next) {
  config = { ...config, ...next };
  applyRuntimeSettings();

  if (vrm) {
    vrm.scene.traverse(object => {
      if (!object.isMesh || !object.material) return;

      const materials = Array.isArray(object.material)
        ? object.material
        : [object.material];

      for (const material of materials) {
        if (!('emissiveIntensity' in material)) continue;

        if (material.userData.tetoBaseEmissive === undefined) {
          material.userData.tetoBaseEmissive =
            material.emissiveIntensity || 0;
        }

        material.emissiveIntensity = runtime.brilho
          ? Math.max(material.userData.tetoBaseEmissive, 0.08)
          : material.userData.tetoBaseEmissive;
      }
    });
  }
}

function rebuildGlbWithoutSkirtPhysics(source) {
  // Este VRM usa o formato legado VRM 0.x. Os grupos de cabelo e saia
  // estão separados pelo campo "comment"; removemos somente "Skirt".
  const view = new DataView(source);

  if (view.getUint32(0, true) !== 0x46546c67) return source;

  const totalLength = view.getUint32(8, true);
  let offset = 12;
  const chunks = [];
  let removed = 0;

  while (offset + 8 <= totalLength) {
    const length = view.getUint32(offset, true);
    const type = view.getUint32(offset + 4, true);
    offset += 8;

    const bytes = new Uint8Array(source, offset, length);

    if (type === 0x4e4f534a) {
      const json = JSON.parse(
        new TextDecoder()
          .decode(bytes)
          .replace(/\0+$/g, '')
          .trim()
      );

      const groups =
        json?.extensions?.VRM?.secondaryAnimation?.boneGroups;

      if (Array.isArray(groups)) {
        const filtered = groups.filter(group => {
          const isSkirt =
            String(group?.comment || '').trim().toLowerCase() === 'skirt';

          if (isSkirt) removed++;
          return !isSkirt;
        });

        json.extensions.VRM.secondaryAnimation.boneGroups = filtered;
      }

      const encoded = new TextEncoder().encode(JSON.stringify(json));
      const paddedLength = Math.ceil(encoded.length / 4) * 4;
      const padded = new Uint8Array(paddedLength);

      padded.fill(0x20);
      padded.set(encoded);
      chunks.push({ type, bytes: padded });
    } else {
      chunks.push({ type, bytes: new Uint8Array(bytes) });
    }

    offset += length;
  }

  let outputLength = 12;
  for (const chunk of chunks) {
    outputLength += 8 + chunk.bytes.length;
  }

  const output = new ArrayBuffer(outputLength);
  const out = new DataView(output);

  out.setUint32(0, 0x46546c67, true);
  out.setUint32(4, 2, true);
  out.setUint32(8, outputLength, true);

  let cursor = 12;

  for (const chunk of chunks) {
    out.setUint32(cursor, chunk.bytes.length, true);
    out.setUint32(cursor + 4, chunk.type, true);

    new Uint8Array(
      output,
      cursor + 8,
      chunk.bytes.length
    ).set(chunk.bytes);

    cursor += 8 + chunk.bytes.length;
  }

  console.info(
    `[Teto] ${removed} grupos de física da saia excluídos; cabelo preservado.`
  );

  return output;
}

function setupScene() {
  scene = new THREE.Scene();

  camera = new THREE.PerspectiveCamera(
    29,
    stage.clientWidth / Math.max(1, stage.clientHeight),
    0.1,
    60
  );

  camera.position.set(0, 1.10, 3.65);
  camera.lookAt(0, 0.90, 0);

  scene.add(new THREE.HemisphereLight(0xffe9ef, 0x4b2633, 1.7));

  keyLight = new THREE.DirectionalLight(0xffffff, 2.0);
  keyLight.position.set(-2.5, 4.5, 3.5);
  keyLight.castShadow = !!config.sombras;
  keyLight.shadow.mapSize.set(512, 512);
  keyLight.shadow.camera.near = 0.1;
  keyLight.shadow.camera.far = 12;
  scene.add(keyLight);

  const fill = new THREE.DirectionalLight(0xff9caf, 0.65);
  fill.position.set(3, 2, -2);
  scene.add(fill);

  const shadowMaterial = new THREE.ShadowMaterial({ opacity: 0.18 });

  floorShadow = new THREE.Mesh(
    new THREE.PlaneGeometry(2.8, 1.15),
    shadowMaterial
  );

  floorShadow.rotation.x = -Math.PI / 2;
  floorShadow.position.y = 0.012;
  floorShadow.receiveShadow = true;
  floorShadow.visible = !!config.sombras;
  scene.add(floorShadow);
}

function setupProceduralBones() {
  const humanoid = vrm?.humanoid;
  if (!humanoid) return;

  const getBone = name => {
    try {
      return humanoid.getNormalizedBoneNode(name);
    } catch (_) {
      return null;
    }
  };

  animBones = {
    leftLeg: getBone('leftUpperLeg'),
    rightLeg: getBone('rightUpperLeg'),
    leftArm: getBone('leftUpperArm'),
    rightArm: getBone('rightUpperArm'),
    spine: getBone('spine'),
    head: getBone('head')
  };
}

async function loadModel() {
  // Etapa 1: confirmar que o VRM já está salvo no celular (baixado na primeira abertura).
  showMessage('1/3 - Procurando o modelo salvo no celular...');

  if (bridge?.isModelInstalled && !bridge.isModelInstalled()) {
    throw new Error(
      'Modelo não instalado. Abra o app Teto e toque em "Ativar Teto" para baixá-lo.'
    );
  }

  let response;

  try {
    response = await fetch('/model/teto.vrm', {
      cache: 'no-store'
    });
  } catch (error) {
    throw new Error(
      `Falha ao conectar ao modelo: ${error?.message || error}`
    );
  }

  if (!response.ok) {
    const detail = await response.text().catch(() => '');

    throw new Error(
      `Não foi possível abrir o VRM (${response.status}): ${
        detail || response.statusText
      }`
    );
  }

  // Etapa 2: ler o VRM do armazenamento privado (sem baixar de novo), mostrando os MB.
  showMessage('2/3 - Lendo o modelo do armazenamento...');

  const contentLength = Number(response.headers.get('content-length') || 0);
  const reader = response.body?.getReader();
  let original;

  if (reader) {
    const chunks = [];
    let receivedBytes = 0;

    while (true) {
      const { done, value } = await reader.read();
      if (done) break;

      if (value && value.byteLength > 0) {
        chunks.push(value);
        receivedBytes += value.byteLength;

        const receivedMB = (receivedBytes / (1024 * 1024)).toFixed(2);

        if (contentLength > 0) {
          const totalMB = (contentLength / (1024 * 1024)).toFixed(2);
          const percent = Math.min(
            100,
            Math.round((receivedBytes / contentLength) * 100)
          );

          showMessage(
            `2/3 - Lendo modelo: ${receivedMB} MB / ${totalMB} MB (${percent}%)`
          );
        } else {
          showMessage(
            `2/3 - Lendo modelo: ${receivedMB} MB`
          );
        }
      }
    }

    const completeBytes = new Uint8Array(receivedBytes);
    let offset = 0;

    for (const chunk of chunks) {
      completeBytes.set(chunk, offset);
      offset += chunk.byteLength;
    }

    original = completeBytes.buffer;
  } else {
    // Compatibilidade com ambientes sem streaming de resposta.
    original = await response.arrayBuffer();

    const receivedMB = (original.byteLength / (1024 * 1024)).toFixed(2);
    showMessage(`2/3 - Modelo lido: ${receivedMB} MB`);
  }

  if (!original || original.byteLength === 0) {
    throw new Error('O arquivo VRM foi recebido vazio.');
  }

  console.info(
    '[Teto] VRM recebido:',
    original.byteLength,
    'bytes'
  );

  // Remover somente a física da saia.
  const safeModel = rebuildGlbWithoutSkirtPhysics(original);

  if (!(safeModel instanceof ArrayBuffer) || safeModel.byteLength < 20) {
    throw new Error(
      'O arquivo recebido não é um GLB válido ou está incompleto.'
    );
  }

  const glbMagic = new DataView(safeModel).getUint32(0, true);

  if (glbMagic !== 0x46546c67) {
    throw new Error(
      'O arquivo recebido não possui assinatura GLB. Verifique o VRM instalado.'
    );
  }

  // Etapa 3: interpretar o VRM com Three.js.
  showMessage('3/3 - Processando modelo...');

  const loader = new GLTFLoader();
  loader.register(parser => new VRMLoaderPlugin(parser));

  let gltf;

  try {
    gltf = await new Promise((resolve, reject) => {
      loader.parse(
        safeModel,
        new URL('model/', window.location.href).href,
        resolve,
        reject
      );
    });
  } catch (error) {
    throw new Error(
      `O Three.js não conseguiu interpretar o VRM: ${
        error?.message || error
      }`
    );
  }

  vrm = gltf.userData.vrm;

  if (!vrm) {
    throw new Error(
      'O GLB foi interpretado, mas os dados VRM não foram encontrados.'
    );
  }

  // A partir daqui o VRM já existe: agora podemos preparar a cena.
  if (VRMUtils?.rotateVRM0) {
    VRMUtils.rotateVRM0(vrm);
  }

  if (VRMUtils?.removeUnnecessaryVertices) {
    VRMUtils.removeUnnecessaryVertices(vrm.scene);
  }

  modelRoot = new THREE.Group();
  scene.add(modelRoot);
  modelRoot.add(vrm.scene);

  vrm.scene.updateMatrixWorld(true);

  const bounds = new THREE.Box3().setFromObject(vrm.scene);
  const size = bounds.getSize(new THREE.Vector3());
  const safeHeight = Math.max(size.y, 0.5);
  const modelScale = 1.62 / safeHeight;
  const center = bounds.getCenter(new THREE.Vector3());

  // Correção: aplicar a escala calculada ao modelo.
  vrm.scene.scale.setScalar(modelScale);

  vrm.scene.position.set(
    -center.x * modelScale,
    -bounds.min.y * modelScale,
    -center.z * modelScale
  );

  vrm.scene.traverse(object => {
    object.frustumCulled = false;

    if (!object.isMesh) return;

    object.castShadow = true;
    object.receiveShadow = true;

    if (!object.material) return;

    const materials = Array.isArray(object.material)
      ? object.material
      : [object.material];

    for (const material of materials) {
      if ('emissiveIntensity' in material && runtime.brilho) {
        material.emissiveIntensity = Math.max(
          material.emissiveIntensity || 0,
          0.08
        );
      }
    }
  });

  setupProceduralBones();
  resizeRenderer();
  showMessage('', false);

  console.info('[Teto] VRM carregado e preparado com sucesso.');
}

function animateModel(dt) {
  if (!vrm) return;

  // Pose de repouso: braços para baixo (vale com ou sem animações).
  if (animBones.leftArm) animBones.leftArm.rotation.z = -ARM_REST;
  if (animBones.rightArm) animBones.rightArm.rotation.z = ARM_REST;

  if (runtime.anim) {
    staticPoseDirty = true;
    const moving = Math.abs(window.TetoMotionSpeed || 0) > 1;
    const frequency = moving ? 8.5 : 1.8;

    const swing = moving
      ? Math.sin(elapsed * frequency) * 0.38
      : Math.sin(elapsed * frequency) * 0.025;

    if (animBones.leftLeg) {
      animBones.leftLeg.rotation.x = swing;
    }

    if (animBones.rightLeg) {
      animBones.rightLeg.rotation.x = -swing;
    }

    if (animBones.leftArm) {
      animBones.leftArm.rotation.x = -swing * 0.48;
    }

    if (animBones.rightArm) {
      animBones.rightArm.rotation.x = swing * 0.48;
    }

    if (animBones.spine) {
      animBones.spine.rotation.z = Math.sin(elapsed * 1.5) * 0.018;
    }

    if (animBones.head) {
      animBones.head.rotation.z = Math.sin(elapsed * 0.8) * 0.018;
    }

    if (modelRoot) {
      modelRoot.position.y =
        Math.sin(elapsed * (moving ? 17 : 2.1)) *
        (moving ? 0.018 : 0.008);

      modelRoot.rotation.y = motionDirection * (moving ? 0.12 : 0.025);
    }

    vrm.update(dt);
  } else if (staticPoseDirty) {
    // Animações desligadas: zera o balanço e aplica a pose parada uma única vez.
    for (const name of ['leftLeg', 'rightLeg', 'leftArm', 'rightArm']) {
      if (animBones[name]) animBones[name].rotation.x = 0;
    }
    if (animBones.spine) animBones.spine.rotation.z = 0;
    if (animBones.head) animBones.head.rotation.z = 0;
    if (modelRoot) {
      modelRoot.position.y = 0;
      modelRoot.rotation.y = 0;
    }
    vrm.update(dt);
    staticPoseDirty = false;
  }
}

function loop(now) {
  requestAnimationFrame(loop);

  motionDirection = window.TetoMotionDirection < 0 ? -1 : 1;

  const targetFps = runtime.fps <= 30 ? 30 : 60;
  const frameInterval = 1000 / targetFps;

  if (now - lastFrame < frameInterval - 1) return;

  const dt = Math.min(
    0.05,
    Math.max(
      0.001,
      (now - (lastFrame || now - frameInterval)) / 1000
    )
  );

  lastFrame = now;
  elapsed += dt;

  const started = performance.now();

  animateModel(dt);

  if (renderer && scene && camera) {
    renderer.render(scene, camera);
  }

  adaptPerformance(now, performance.now() - started);
}

function startDrag(event) {
  if (event.button !== undefined && event.button !== 0) return;

  pointer = {
    id: event.pointerId,
    x: event.clientX,
    y: event.clientY,
    time: performance.now(),
    vx: 0,
    vy: 0
  };

  samples = [{
    x: event.clientX,
    y: event.clientY,
    t: pointer.time
  }];

  try {
    stage.setPointerCapture(event.pointerId);
  } catch (_) {
    // A captura pode não estar disponível em alguns WebViews.
  }

  bridge?.beginDrag?.();
  event.preventDefault();
}

function moveDrag(event) {
  if (!pointer || pointer.id !== event.pointerId) return;

  const dx = event.clientX - pointer.x;
  const dy = event.clientY - pointer.y;

  pointer.x = event.clientX;
  pointer.y = event.clientY;

  bridge?.dragBy?.(dx, dy);

  const now = performance.now();

  samples.push({
    x: event.clientX,
    y: event.clientY,
    t: now
  });

  while (samples.length > 3 && now - samples[0].t > 110) {
    samples.shift();
  }

  if (samples.length >= 2) {
    const first = samples[0];
    const last = samples[samples.length - 1];
    const elapsedMs = Math.max(1, last.t - first.t);

    pointer.vx = (last.x - first.x) * 1000 / elapsedMs;
    pointer.vy = (last.y - first.y) * 1000 / elapsedMs;
  }

  event.preventDefault();
}

function endDrag(event) {
  if (!pointer || pointer.id !== event.pointerId) return;

  bridge?.release?.(pointer.vx || 0, pointer.vy || 0);
  pointer = null;

  event.preventDefault();
}

stage.addEventListener('pointerdown', startDrag, { passive: false });
stage.addEventListener('pointermove', moveDrag, { passive: false });
stage.addEventListener('pointerup', endDrag, { passive: false });
stage.addEventListener('pointercancel', endDrag, { passive: false });

window.addEventListener('resize', resizeRenderer);

window.TetoRenderer = { setConfig };

async function init() {
  readConfig();
  readDeviceProfile();

  runtime = effectiveSettings();

  setupScene();
  makeRenderer();
  applyRuntimeSettings();

  try {
    await loadModel();
    requestAnimationFrame(loop);
  } catch (error) {
    console.error('[Teto Overlay]', error);
    showMessage(error?.message || 'Erro ao carregar a personagem.');
  }
}

init();
            
