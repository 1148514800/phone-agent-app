# Novel Reader v0.1.4 — 跨平台悬浮小说阅读器

一款轻量、离线、极简的桌面悬浮 TXT 小说阅读器，基于 Python 3.12 + PySide6（`PySide6-Essentials`），支持 macOS 与 Windows。

## 核心特性

- **无感悬浮交互**：始终置顶、无系统标题栏。悬浮模式下，鼠标移入阅读区域立即显示（实测真实鼠标端到端响应 < 40ms），移出立即完全隐藏且不拦截底层应用的鼠标事件，自动显示时不抢占其他应用的键盘焦点。
- **三种运行模式**：
  - **固定模式**（默认启动）：打开即持续显示，方便即刻阅读与拖动定位。
  - **悬浮模式**：鼠标移入阅读区域立即显示（实测端到端响应 < 40ms），移出立即完全隐藏且不拦截底层应用的鼠标事件。
  - **暂停模式**：持续隐藏，鼠标移入也不会显示（老板键一键切换）。
- **背景透明模式（纯文字）**：一键隐藏背景、边框、阴影与工具栏，仅在屏幕上显示小说文字；支持独立的**文字深浅（20%–100%）**、**文字加粗**与文字颜色快选；鼠标移至窗口顶部边缘自动浮现「退出透明」与拖动浮条，同时支持全局快捷键（`Ctrl+Option+T` / `Ctrl+Alt+T`）、右键菜单和托盘菜单一键退出透明模式。
- **低开销检测机制**：采用 `30ms` 定时器轮询全局鼠标坐标（`QCursor.pos()`），不依赖隐藏窗口自身事件，不需要系统辅助功能或高权限全局输入监听。
- **TXT 阅读、编码识别与大文件支持**：
  - 自动识别 `UTF-8`、`UTF-8 BOM`、`UTF-16`（含无 BOM）、`GBK`、`GB18030`、`Big5` 编码，并支持在设置或托盘菜单中一键手动切换编码且按书籍持久化。
  - 自动识别中英文常见章节标题（无章节时仍可正常全文滚动阅读）。
  - 后台线程异步加载（带任务代次防竞争保护）+ 滑动窗口渲染与精确 UTF-16 字符索引映射，支持数 MB 长篇小说及含表情/生僻字文本平滑阅读不卡顿、跳转不偏移。
  - 自动保存每本小说的阅读进度、编码偏好、窗口位置/大小与排版设置，重启即恢复。
- **极简界面与防干扰保护**：
  - 默认 `480×360` 位于主屏右下角，米白护眼背景（`#F7F3E9`）配深色文字（`#2C2A29`）。
  - 支持顶部栏自由拖动、四边四角自由缩放，以及字体、字号、行间距、主题色与透明度实时调整。
  - 拖动、缩放、打开目录、设置窗口、文件选择器和托盘菜单期间自动锁定，不会被自动隐藏打断。
- **多显示器与异常恢复**：支持多屏、不同 DPI 缩放与负坐标；外接显示器拔除后自动将窗口恢复至主屏可见区域。

## 环境要求

- Python 3.12（由 `uv` 自动管理隔离环境）
- [uv](https://docs.astral.sh/uv/)
- 运行时仅依赖 `PySide6-Essentials`（离线运行，无网络与 AI 依赖）

## 安装与启动

进入 `desktop-novel-reader/` 目录执行：

```bash
cd desktop-novel-reader
uv sync --python 3.12
```

### macOS 启动

```bash
./scripts/run_macos.sh
# 或直接指定要打开的 TXT 小说：
./scripts/run_macos.sh /path/to/novel.txt
```

### Windows 启动

```bat
scripts\run_windows.bat
REM 或指定本地 TXT 小说：
scripts\run_windows.bat C:\path\to\novel.txt
```

### 常用命令行参数

- `novel-reader [book.txt]`：启动并直接打开指定 TXT 文件
- `--mode hover|pinned|paused`：启动时覆盖模式
- `--config-dir <dir>`：指定自定义配置与进度保存目录
- `--no-hotkeys`：禁用全局快捷键注册

## 使用说明

1. **导入小说**：点击顶部「导入」按钮、直接将 `.txt` 文件拖入阅读窗口，或通过系统托盘 / macOS 菜单栏图标选择「导入本地 TXT 小说...」。
2. **移动与缩放**：按住顶部栏拖动窗口位置；拖动窗口四边或四角调整大小。
3. **章节与进度**：点击顶部「目录」跳转章节，底部栏提供「上一章 / 下一章」与当前阅读百分比。
4. **手动切换编码**：如遇罕见编码或简繁误判，可在托盘菜单「文本编码」或「阅读设置 → 文本编码」中手动选择 `UTF-8` / `GB18030` / `Big5` / `UTF-16` / `自动识别`。
5. **模式切换与托盘入口**：
   - 通过 macOS 顶部菜单栏图标或 Windows 系统托盘图标随时切换模式、预览窗口位置、重置窗口到右下角、打开设置或退出程序。
   - **默认全局快捷键**（若与系统/其他软件冲突而注册失败，托盘菜单始终可用）：
     - macOS：`Ctrl+Option+P`（暂停/恢复）、`Ctrl+Option+F`（固定/悬浮）、`Ctrl+Option+R`（循环模式）、`Ctrl+Option+T`（开启/退出背景透明）
     - Windows：`Ctrl+Alt+P`（暂停/恢复）、`Ctrl+Alt+F`（固定/悬浮）、`Ctrl+Alt+R`（循环模式）、`Ctrl+Alt+T`（开启/退出背景透明）
6. **数据存储位置**：
   - macOS：`~/Library/Application Support/NovelReader/state.json`
   - Windows：`%APPDATA%\NovelReader\state.json`

## 打包为独立应用（PyInstaller）

### macOS（生成 `.app`）

```bash
cd desktop-novel-reader
./packaging/build_macos.sh
# 产物：dist/NovelReader.app（已配置 LSUIElement=true，无 Dock 图标、常驻菜单栏）
```

### Windows（生成 `.exe` 目录包）

```bat
cd desktop-novel-reader
packaging\build_windows.bat
REM 产物：dist\NovelReader\NovelReader.exe
```

## 运行测试

```bash
cd desktop-novel-reader
uv run pytest -v
```
