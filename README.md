# 墨匣 (Moxia) · 全能写作 · 导图 · 参考书架工作台 (Android v155)

## v155 全面响应速度与稳定性优化
1. **消灭全部 5 处残留同步网络阻塞**：将 AI 生图、AI 生视频、视频状态查询、WebDAV 云盘上传与 WebDAV 云盘拉取全部升级为真异步 `await asyncNativeHttp()`，任何网络/同步操作期间界面 0 卡顿、可自由切换与操作。
2. **后台线程池化 + 95 秒超时自愈**：`MainActivity.kt` 引入 `Executors.newCachedThreadPool()` 统一调度后台网络请求，并用 `try/catch` 保证回调必达；前端 `asyncNativeHttp` 增加 95 秒超时自动清理，杜绝请求悬空。
3. **全局零延迟触控响应**：为全站按钮、书架卡片、导航、侧边栏与胶囊标签启用 `touch-action: manipulation`（消除 Android WebView 300ms 点击延迟）与 `0.08s` 轻快按压反馈，操作更跟手。
4. **全局运行时错误兜底**：补齐 `window.onerror` 监听，防止偶发异常导致交互静默卡死。
