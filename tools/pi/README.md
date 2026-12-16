# 重新构建 Pi 调度桥

应用已经包含打包后的 pi.mjs。只有修改调度桥时才需要在 Linux ARM64 主机重建，Node.js 22.19+，安装 npm 和 tar。从此目录执行：

~~~bash
npm pack --ignore-scripts @earendil-works/pi-agent-core@1.10.0 @earendil-works/pi-ai@1.10.0 @earendil-works/pi-schema@1.10.0 esbuild@0.27.2 @esbuild/linux-arm64@0.27.2
node build.mjs
node ../bridge.test.mjs
~~~

构建程序对照 package-lock.json 中五项 SHA-512 校验和验证归档。修改生成的 pi.mjs 后，按 [构建指南](../../BUILDING.md) 更新构建和运行时校验值。
