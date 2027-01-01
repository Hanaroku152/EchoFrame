# Pages 浏览器回归（#60）

在 front 目录使用 Node 22。首次运行安装依赖和 Chromium，每次改动前端后重新构建 Pages。

~~~sh
npm ci
npx playwright install --only-shell chromium
npm run build:pages
npm run test:browser
npx playwright show-report
~~~

测试使用 127.0.0.1:46160 上的本地预览服务，阻止页面请求外部资源。CI 的 frontend 任务同时执行前端单测、生产构建和 Pages 构建。下载 pages-browser-report 并解压后，可用 npx playwright show-report 加解压目录查看截图及失败详情。保留期 14 天。

首页、视频 1001、搜索“山湖”和“AI”、助手及 Trace Studio 各检查 360、390、768、1280、1440 五档 CSS 像素宽度。未捕获的页面异常、关键内容不可见或超过溢出上限均导致失败。另用 Tab 和 Enter 在助手与运行追踪之间往返。

## 如何读报告

基线来自 df86ca5。仅播放页和两个搜索场景在 360、390、768 宽度下分别允许最多 730、700、322 像素整页溢出。实际溢出写入报告注释。#51、#52 修复时同步下调或移除 tests/browser/pages.spec.cjs 里的对应上限。其他组合上限为零。

截图供人工对照，不自动判定像素差异、局部遮挡或焦点样式。静态页面不覆盖真实账号、工作台编辑与审批、异常恢复或真机交互。这些项目仍需在 #53、#54 交付后验收。
