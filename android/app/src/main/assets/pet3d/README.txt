胖嘟真实 3D 宠物资源

pet.js 使用 Three.js 实时绘制立体网格、材质、光照与关节运动，不使用 2D 图片帧。
内置形象是程序化风格化初始角色，不代表已把用户提供的插画转换为三维模型。
导入自包含动画 GLB，或通过用户配置的 Meshy 兼容服务生成并绑定骨骼后，可替换初始角色。
暂停时停止动作，角度稳定后停止不必要的 GPU 重绘；熄屏、锁屏、手机控制任务期间隐藏并暂停。

Third-party dependency:
Three.js 0.160.1, MIT License, source package https://www.npmjs.com/package/three/v/0.160.1
Bundled local copies: three.module.js, GLTFLoader.js, BufferGeometryUtils.js.
GLTFLoader/BufferGeometryUtils import paths were changed to local relative paths.
License is preserved in vendor/THREE-LICENSE.txt. Runtime never depends on a CDN.

Implementation references checked 2026-11-06:
https://docs.meshy.ai/en/api/multi-image-to-3d
https://docs.meshy.ai/en/api/rigging
https://developer.android.com/develop/background-work/services/fgs/service-types

Meshy multi-image API accepts 1–4 references. Generation and rigging may each cost credits.
No paid request is made during development validation. Server/API credentials are only supplied by the user inside the app.
Stopping local polling does not cancel or refund an already-submitted upstream job.
No claim is made that arbitrary third-party app layers can be traversed or that wallpaper rendering is included.
