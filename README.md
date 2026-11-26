# MA-Mapping (KMMapper)

Android 键鼠映射工具：把外接键盘鼠标的输入映射成游戏内的触控操作，用于在 Android 设备上玩移动端射击/动作游戏。

采用 **Kotlin + Shizuku** 方案，通过读取 `/dev/input` 的 evdev 事件并使用 shell 权限注入合成触控事件，**无需 Root**。

## 功能

- 键鼠 → 触控映射：WASD 摇杆、鼠标视角、开火/技能按键
- 应用列表自动识别已安装游戏，每个游戏独立配置
- 编辑器两套形态：
  - 应用内编辑器（16:9 横屏画布预览）
  - 游戏内悬浮编辑器（覆盖在真实画面上，按真实像素坐标摆放控件）
- 控件类型：按键、摇杆（四方向）、鼠标视角区、鼠标按键，支持长按 / 单击 / 连点三种触发模式
- 映射运行时悬浮提示层与可拖动的"映射"圆钮（不遮挡画面）
- 设备诊断：显示捕获到的输入设备与实际事件量

## 技术栈

| 项 | 值 |
| --- | --- |
| 语言 | Kotlin |
| 构建 | Gradle 8.6 + AGP 8.4.2 |
| minSdk / targetSdk | 26 / 34 |
| 权限方案 | Shizuku（user service + shell 权限注入） |
| 输入后端 | `/dev/input` evdev 读取 + `INJECT_INPUT_EVENT_MODE_ASYNC` 注入 |

## 构建

前置条件：

- JDK 21（Android Studio 自带的 JBR 21 亦可）
- Android SDK（`local.properties` 中配置 `sdk.dir`，该文件不入库）

```bash
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## 使用前提

1. 设备安装 [Shizuku](https://shizuku.rikka.app/) 并通过无线调试或 adb 启动服务
2. 授予本应用 Shizuku 权限
3. 授予悬浮窗权限
4. 外接键盘鼠标（USB 扩展坞或蓝牙）

## 调试入口（Debug 构建）

```bash
# 直接拉起指定包的映射会话
adb shell am start -n com.marcus.kmmapper/.ui.MainActivity \
  --es debug_start_package com.tencent.tmgp.nz

# 直接打开游戏内悬浮编辑器
adb shell am start -n com.marcus.kmmapper/.ui.MainActivity \
  --es debug_open_editor com.tencent.tmgp.nz
```

## 目录结构

```
app/src/main/java/com/marcus/kmmapper/
├── core/         数据模型、配置存取、映射核心
├── engine/       映射引擎（事件 → 触控注入）
├── input/        输入后端（Shizuku / 无障碍）
├── service/      前台服务、悬浮窗、悬浮编辑器
└── ui/           主界面与画布编辑器
```

## 许可

见 [LICENSE](LICENSE)。
