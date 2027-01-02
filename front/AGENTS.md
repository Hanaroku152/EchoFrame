# 前端

- 在 front/ 执行 npm ci、npm run test:agent、npm run build 和 npm run build:pages。隔离真实服务和 Pages 演示数据。
- 复用已有组件和主题变量。核对加载、空数据、失败、键盘操作和窄屏布局。
- 双构建后执行 npx playwright install --only-shell chromium 和 npm run test:browser。检查改动页面截图，在 PR 记录验证的视口和数据模式。
- 凡涉及用户可见的界面或交互改动，改代码前先截取或录制改前基线，PR 中附同场景、同演示数据、同视口（桌面与移动端）的改前与改后对照截图；涉及点击流程、弹窗、展开收起或动效时附简短录屏或动图。截图与录屏直接贴入 PR 描述而不提交进仓库，上传前确认无密钥、隐私或本机路径；仅修改文档或不影响界面表现的改动在 PR 注明“无界面改动”及原因。
