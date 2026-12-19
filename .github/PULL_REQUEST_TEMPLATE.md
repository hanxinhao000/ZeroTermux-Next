## 变更内容 / What changed

<!-- 一两句话说明这个 PR 做了什么。关联的 issue 写在这里，例如 Closes #12。
     One or two sentences on what this PR does. Link related issues here, e.g. Closes #12. -->

## 为什么 / Why

<!-- 要解决的问题或需求，以及为什么非改不可。请给出证据：修问题附复现步骤、设备与系统版本、应用版本和日志；
     加功能写明在源码里查过哪些地方（文件位置）、已有的实现、扩展点或插件为什么做不到。改变设计文档里的规则时，在同一个 PR 里修改文档。
     The problem or need being solved, and why the change is necessary. Give evidence: for a fix, reproduction steps, device and OS version, app version, and logs;
     for a feature, which parts of the source were checked (file locations) and why the existing implementation, extension points, or plugins cannot do it. When changing a rule in the design documents, update the document in the same PR. -->

## 验证方式 / How it was verified

<!-- 在什么设备或模拟器上、做了哪些操作、看到了什么结果。界面改动请附截图。
     On which device or emulator, which operations were performed, and what results were seen. Attach screenshots for interface changes. -->

## 自查 / Checklist

- [ ] 用了 AI 工具时，动手前已让它读完整个项目的文档和源码
  If AI tools were used, they read all of the project's documents and source code before starting
- [ ] 我亲自运行并验证过这些改动，能解释每一处修改，并对它负责
  I ran and verified these changes myself, can explain each modification, and am responsible for them
- [ ] `./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment` 通过，没有新增 lint 错误
  Passes with no new lint errors
- [ ] 本 PR 不含界面改动；含界面改动时，已得到界面与交互设计者 [gougego](https://github.com/gougego) 的许可，并在上面写明在哪里得到的许可
  This PR has no interface changes; if it does, the UI and interaction designer [gougego](https://github.com/gougego) approved them, and where the approval was given is stated above
- [ ] 界面改动已检查简体中文和英语、浅色和深色；改动布局时也检查了 150% 字号和横屏；已打开 TalkBack 只用读屏走过改动涉及的流程
  Interface changes checked in Simplified Chinese and English, light and dark; layout changes also checked at 150% font size and in landscape; the changed flows walked through with TalkBack only
- [ ] 新文案同时写进了中文和英文资源
  New copy was added to both the Chinese and English resources
- [ ] 新增的页面或状态已按 `doc/development.md` 的复现方法在设备上验证
  New pages or states were reproduced on a device per `doc/development.md`
- [ ] 相关文档（`doc/`）已同步更新
  Related documents (`doc/`) are updated
