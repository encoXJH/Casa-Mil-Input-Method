# 米拉之家输入法 · CasaMila IME

打字全程离线、AI 只在主动召唤时才联网的中文安卓输入法。纯 Java + Android 框架实现，无 AndroidX 依赖。

- 包名：`com.casamila.ime`
- 当前源码版本：**2.11.4（versionCode 19）**
- 系统要求：Android 7.0 及以上（minSdk 24 / targetSdk 34 / compileSdk 34）

## 下载与演示

- **安装包**：见 [Releases](../../releases)（APK 约 122MB，含离线语音模型）
- **宣传演示视频**：[米拉之家输入法-宣传片-v8.mp4](docs/米拉之家输入法-宣传片-v8.mp4)
- **功能与 UI 完整说明**：[docs/米拉之家输入法-2.9改名版-功能与UI说明.md](docs/米拉之家输入法-2.9改名版-功能与UI说明.md)
- **2.9 改名版改动记录**：[docs/改动说明.md](docs/改动说明.md)

## 功能一览

### 输入核心（全离线）
- 全拼 / 简拼 / 前缀补全 / 模糊音容错 / 渐进组词，本地词库约 12 万条
- 智能 T9 九键：打 `64426` 直接出「你好」，本地消歧不联网
- 落下即上屏、按键气泡、逗号长按三气泡（`。？@` / `.?@`）
- 按键纠错学习（手指画像）、按键震动反馈（默认关闭，轻 / 中 / 强三档）
- 候选首字优先、第二字智能联想、上屏后联想、用户记忆

### 外观
- 4 套主题（米拉之家 / 敦煌 / 莫兰迪 / 经典）× 明暗两版，支持跟随系统 / 强制浅色 / 强制深色
- 高迪风不规则曲线键帽，随点击热点轻微变形（热区不变）
- 字母键按使用频次深浅上色，可关闭

### AI（仅主动触发时联网）
- **改写 / 问答双按钮**，各有独立资料库：资料可导入 TXT / MD / Word / PDF（本地解析），可接收微信分享
- **AI 检测只读面板**：只列检测点，不写回输入框
- **接口通用**：兼容任意 OpenAI 格式接口（DeepSeek、Kimi、MiniMax、通义千问、智谱、OpenRouter 等），URL / 模型 / Key 均可自定义
- **模型列表自动获取**：设置页一键拉取 `/models` 并点选，也可手动填写
- Key 仅本机保存，密码态输入

### 语音与识别
- 长按空格离线语音输入，边说边出字（sherpa-onnx Paraformer，模型内置，不上传音频）
- 中文截图 OCR（ML Kit，模型随包提供）

### 效率工具
- 常用语（键盘内联增删）、剪贴板历史、Emoji 面板
- 词库导入 / 导出 / 从文档提取新词，自造词管理

## 构建

环境：JDK 17、Android SDK 34、Gradle 8.7（已带 wrapper）。

```bash
# Windows
gradlew.bat assembleRelease
# Linux / macOS
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

注意：
- 签名文件 `app/casamila.jks` 未随仓库发布，请放入自己的 keystore（别名与口令见 `app/build.gradle` 的 `signingConfigs`），或改用本地 debug 签名。
- 两个大二进制文件不在 git 仓库中，请从 [Releases](../../releases) 下载后放到对应位置：
  - `model.int8.onnx`（81.8MB，离线语音模型）→ `app/src/main/assets/model.int8.onnx`
  - `sherpa-onnx-1.12.18.aar`（38.6MB）→ `app/libs/sherpa-onnx-1.12.18.aar`

## 隐私

打字、候选、联想、记忆、语音识别全部离线完成；仅在你主动点击 AI 改写 / 问答 / 检测或测试连接时联网。API Key 只存本机。
