状态：已实施

# Apple Silicon 本地 Android 模拟器 GPU 默认模式

## 目标

让 Apple Silicon 本地开发的 `auto` 优先使用 Metal，并在模拟器启动失败且完成清理后回退一次 `swangle`。修复 macOS 默认 pytest 临时目录下的 Unix socket 路径超长。

## 范围

本机 Android 模拟器启动器、相关 Python 单测和开发文档。CI、发布流程及应用逻辑不在变更范围内。

## 方案

1. 测试夹具在 X11 临时目录内以相对文件名绑定 Unix socket，保留真实 socket 类型和原有所有权检查。
2. 在 Apple Silicon 上用隔离 Pad AVD 验证无头和开窗的显式 `host` 模式，确认 Metal、应用启动和两种模式的截图。
3. Apple Silicon 的本地 `auto` 复用现有的 `host` 启动与单次软件回退。Intel Mac 继续选 `swangle`，显式模式继续按用户指定值执行。

## 验收

开发工具改动，执行仓库静态检查和默认路径的启动器单测。用隔离 AVD 验证修改后的 `auto` 启动，以及通过受控的模拟器启动失败验证单次回退，核对运行实例和端口释放。平台选择用 `test_macos_gpu_plan` 覆盖 Apple Silicon、Intel Mac 和显式模式。

- Apple M1 Pro、Android Emulator 37.2.12.0 实测。Phone 无头与 Pad 开窗均通过 `auto` 使用 Metal 并安装启动应用，截图分别为 1080×1920 和 2560×1600。Pad 显式 `host` 的开窗初测出现一次 Pixel Launcher ANR，复跑及 `auto` 验收未复现。
- 注入一次 `host` 渲染器启动失败后走通真实 `swangle` 开机。记录的启动尝试只有 `host` 和 `swangle`，验证实例退出后端口已释放。Intel Mac 仅覆盖单测。

## 回滚

本地可显式传入 `ANDROID_EMU_GPU=swangle`。代码回滚只涉及本机启动策略、测试和说明。
