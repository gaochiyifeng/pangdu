import * as THREE from './vendor/three.module.js';
import { GLTFLoader } from './vendor/GLTFLoader.js';

const canvas=document.getElementById('scene'), status=document.getElementById('status');
let renderer,scene,camera,character,mixer,walkAction,phase=0,last=0,ready=false,walking=false,active=true,angle=.2,targetAngle=.2,custom=false,dirty=true,frames=0;
const limbs=[];
const knees=[];
function report(text){status.textContent=text;try{window.PangduPet?.report(text);}catch{}}
function mat(color,roughness=.7){return new THREE.MeshStandardMaterial({color,roughness,metalness:.06});}
const skin=mat('#e6b5a4'),hair=mat('#536080'),gown=mat('#492467'),edge=mat('#9b74c3'),shoe=mat('#41132f'),sole=mat('#bb2349'),white=mat('#fff9f7'),eye=mat('#423354');
function mesh(geometry,material,x=0,y=0,z=0,parent=character){const o=new THREE.Mesh(geometry,material);o.position.set(x,y,z);parent.add(o);return o;}
function ellipsoid(material,x,y,z,sx,sy,sz,parent=character){const o=mesh(new THREE.SphereGeometry(1,24,16),material,x,y,z,parent);o.scale.set(sx,sy,sz);return o;}
function limb(x,y,material,length,radius,name){const joint=new THREE.Group();joint.position.set(x,y,0);joint.name=name;character.add(joint);mesh(new THREE.CapsuleGeometry(radius,length,6,12),material,0,-length/2,0,joint);limbs.push(joint);return joint;}
function leg(x,name){const hip=new THREE.Group();hip.position.set(x,1.03,0);hip.name=name;character.add(hip);mesh(new THREE.CapsuleGeometry(.067,.28,6,12),skin,0,-.14,0,hip);const knee=new THREE.Group();knee.position.y=-.32;hip.add(knee);mesh(new THREE.CapsuleGeometry(.053,.29,6,12),skin,0,-.145,0,knee);ellipsoid(shoe,0,-.38,.08,.09,.075,.19,knee);mesh(new THREE.BoxGeometry(.14,.025,.27),sole,0,-.44,.10,knee);mesh(new THREE.CylinderGeometry(.025,.018,.14,8),shoe,0,-.45,-.035,knee);limbs.push(hip);knees.push(knee);return hip;}
function builtIn(){
  character=new THREE.Group();scene.add(character);
  // This is actual mesh geometry with articulated joints, not a billboard or sprite.
  // The starter design is deliberately stylized; imported GLB replaces it entirely.
  leg(-.16,'legLeft');leg(.16,'legRight');
  mesh(new THREE.CylinderGeometry(.20,.30,.47,28),gown,0,1.21,0);
  mesh(new THREE.CylinderGeometry(.21,.37,.56,28,1,true,Math.PI*.1,Math.PI*1.8),gown,0,.83,0);
  mesh(new THREE.TorusGeometry(.23,.025,8,36),edge,0,1.03,0).rotation.x=Math.PI/2;
  ellipsoid(gown,0,1.42,0,.29,.18,.16);
  const armL=limb(-.34,1.48,gown,.43,.062,'armLeft'),armR=limb(.34,1.48,gown,.43,.062,'armRight');
  ellipsoid(skin,0,-.51,0,.065,.09,.055,armL);ellipsoid(skin,0,-.51,0,.065,.09,.055,armR);
  mesh(new THREE.CylinderGeometry(.075,.085,.20,14),skin,0,1.65,0);
  ellipsoid(skin,0,1.92,.015,.245,.30,.235);
  ellipsoid(hair,0,1.98,-.075,.266,.31,.235);
  // Keep facial plane in front of the cap; geometry remains visible from every angle.
  ellipsoid(skin,0,1.92,.090,.225,.267,.205);
  for(const side of [-1,1]){
    ellipsoid(hair,side*.235,1.65,-.08,.095,.37,.14);
    ellipsoid(hair,side*.22,1.35,-.15,.12,.27,.14);
    ellipsoid(white,side*.095,1.96,.269,.066,.045,.017);
    ellipsoid(eye,side*.095,1.96,.286,.026,.037,.012);
    ellipsoid(white,side*.086,1.976,.297,.009,.012,.005);
  }
  for(let i=0;i<7;i++){const bang=ellipsoid(hair,(i-3)*.062,2.12,.18,.053,.12,.07);bang.rotation.z=(i-3)*-.14;}
  ellipsoid(skin,0,1.88,.300,.022,.027,.022);
  ellipsoid(mat('#b96f7d'),0,1.81,.271,.041,.010,.010);
  const gem=mesh(new THREE.OctahedronGeometry(.07),edge,.23,2.15,.035);gem.rotation.z=.3;
  const hairBack=ellipsoid(hair,0,1.52,-.23,.23,.52,.13);hairBack.name='hairBack';
  mesh(new THREE.OctahedronGeometry(.045),edge,0,1.54,.17);
  character.position.y=-.1;
  return character;
}
function resize(){if(!renderer)return;const w=Math.max(1,canvas.clientWidth),h=Math.max(1,canvas.clientHeight);renderer.setSize(w,h,false);camera.aspect=w/h;camera.updateProjectionMatrix();dirty=true;}
function disposeObject(object){object?.traverse(o=>{o.geometry?.dispose();const mats=Array.isArray(o.material)?o.material:[o.material];for(const m of mats){if(!m)continue;for(const key of Object.keys(m))if(m[key]?.isTexture)m[key].dispose();m.dispose();}});}
async function loadCustom(){
  try{
    report('正在读取本地 3D 模型…');
    const loader=new GLTFLoader();
    const gltf=await loader.loadAsync('/model/pet.glb');
    const box=new THREE.Box3().setFromObject(gltf.scene),size=box.getSize(new THREE.Vector3());
    if(!Number.isFinite(size.y)||size.y<.001||!gltf.animations.length)throw Error('模型需要完整网格和骨骼动画');
    const candidate=new THREE.Group();const center=box.getCenter(new THREE.Vector3());gltf.scene.position.set(-center.x,-box.min.y,-center.z);candidate.add(gltf.scene);candidate.scale.setScalar(2.15/size.y);
    const candidateMixer=new THREE.AnimationMixer(gltf.scene);
    const original=gltf.animations.find(c=>/walk|走/i.test(c.name))||gltf.animations[0];
    const clip=original.clone();
    // Overlay travel is controlled by Android; keep a locomotion clip in place.
    for(const track of clip.tracks){if(track.name.endsWith('.position')&&/hips|pelvis|root|armature/i.test(track.name)&&track.getValueSize()===3){const x=track.values[0],z=track.values[2];for(let i=0;i<track.values.length;i+=3){track.values[i]=x;track.values[i+2]=z;}}}
    const candidateAction=candidateMixer.clipAction(clip);candidateAction.play();candidateAction.paused=!walking;
    scene.remove(character);disposeObject(character);limbs.length=0;knees.length=0;
    character=candidate;mixer=candidateMixer;walkAction=candidateAction;scene.add(character);custom=true;dirty=true;report('');
  }catch(error){report(custom?'新模型加载失败，保留当前形象':'3D 文件加载失败，已使用内置形象');}
}
function render(now){
  requestAnimationFrame(render);if(!active||!ready||now-last<1000/30)return;
  const dt=Math.min((now-last)/1000,.05);last=now;
  const difference=Math.atan2(Math.sin(targetAngle-angle),Math.cos(targetAngle-angle));
  if(!walking&&!dirty&&difference===0)return;
  angle=Math.abs(difference)<.002?targetAngle:angle+difference*.14;character.rotation.y=angle;
  if(custom){if(walkAction)walkAction.paused=!walking;if(walking)mixer.update(dt);}
  else{
    if(walking)phase+=dt*7.2;
    const stride=walking?Math.sin(phase)*.48:0;
    limbs[0].rotation.x=stride;limbs[1].rotation.x=-stride;limbs[2].rotation.x=-stride*.68;limbs[3].rotation.x=stride*.68;
    knees[0].rotation.x=Math.max(0,-stride)*1.2;knees[1].rotation.x=Math.max(0,stride)*1.2;
    character.position.y=-.1+(walking?Math.abs(Math.cos(phase))*.025:0);
  }
  renderer.render(scene,camera);dirty=false;frames++;
}
window.Pet3D={
  viewport(widthPixels,heightPixels){const ratio=window.devicePixelRatio||1;if(widthPixels>0&&heightPixels>0){canvas.style.width=`${widthPixels/ratio}px`;canvas.style.height=`${heightPixels/ratio}px`;resize();}},
  state(moving,direction=1){const next=Boolean(moving);dirty=dirty||walking!==next;walking=next;targetAngle=moving?(direction<0?-1.0:1.0):.2;},
  active(value){active=Boolean(value);last=performance.now();dirty=true;},
  turn(value){targetAngle=Number(value)||0;dirty=true;},
  useCustom(){if(ready)loadCustom();},
  info(){return {ready,custom,walking,active,frames,webgl:Boolean(renderer),meshCount:scene?scene.children.length:0,canvasWidth:canvas.width,canvasHeight:canvas.height};}
};
try{
  renderer=new THREE.WebGLRenderer({canvas,alpha:true,antialias:true,powerPreference:'low-power'});renderer.setPixelRatio(Math.min(devicePixelRatio,1.5));renderer.setClearColor(0,0);renderer.outputColorSpace=THREE.SRGBColorSpace;renderer.toneMapping=THREE.ACESFilmicToneMapping;renderer.toneMappingExposure=1.45;
  scene=new THREE.Scene();camera=new THREE.PerspectiveCamera(35,1,.1,30);camera.position.set(0,1.25,4.8);camera.lookAt(0,1.05,0);
  scene.add(new THREE.HemisphereLight('#ffffff','#635479',2.4));const key=new THREE.DirectionalLight('#fff4ed',3.2);key.position.set(-3,4,5);scene.add(key);const rim=new THREE.DirectionalLight('#c4b4ff',2);rim.position.set(2,2,-3);scene.add(rim);
  builtIn();resize();new ResizeObserver(resize).observe(canvas);ready=true;report('');
  if(new URLSearchParams(location.search).get('custom')==='1')loadCustom();requestAnimationFrame(render);
}catch(error){report('此设备的 WebView 未提供可用的 3D 图形环境');}
document.addEventListener('visibilitychange',()=>{active=!document.hidden;last=performance.now();});
