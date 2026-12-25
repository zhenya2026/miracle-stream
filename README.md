# miracle-stream（阶段0探针）

自研安卓串流客户端，连接电脑端星核 StarCore（魔改 Sunshine）。不用 Moonlight/阿西西代码，从零写。

当前是阶段0探针：验证能否与星核完成 PIN 配对并启动会话（拿到 RTSP 地址）。没有画面、没有输入。

## 用法

1. 手机和电脑连同一局域网，电脑星核保持运行。
2. 打开 App，填电脑 IP，点「1 查主机」。
3. 点「2 配对」，在电脑星核界面输入 App 显示的 4 位 PIN。
4. 点「3 应用列表」，再点「4 启动会话」。
5. 日志全程显示，可一键复制。拿到 `sessionUrl0=rtspenc://...` 即阶段0通过。

## 构建

Codemagic 免费 Mac mini M2 实例，`codemagic.yaml` 工作流 `miracle-stream-debug`，产物 debug APK。
本地构建需要 JDK 21 + Android SDK 34，`gradle :app:assembleDebug`（仓库未带 wrapper，CI 会自动下载 Gradle 8.7）。

包名 `com.miracle.stream`，compileSdk 34，minSdk 26，纯 Java 零第三方依赖。
