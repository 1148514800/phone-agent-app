Novel Reader（Linux x64）使用说明

适用：统信 UOS 20+ / Deepin 20+ / Ubuntu 20.04+ / Debian 10+ 等 x86_64 系统。

启动：
  1. 先把压缩包完整解压成文件夹。
  2. 双击 NovelReader，在弹窗中点「运行」；
     或在本文件夹空白处右键「在终端中打开」，执行：./run.sh

启动后窗口出现在屏幕右下角，系统托盘（右下角任务栏）会出现书本图标。

如果仍然没有反应：
  - 右键 NovelReader 选择「在终端中运行」，把终端里的报错截图发给开发者；
  - 或查看日志：~/.config/novel-reader/novel-reader.log 和 launcher.log
  - 在终端执行 uname -m 确认架构：输出 x86_64 才能使用本包；
    若为 aarch64 / loongarch64 / mips64，需要对应架构的版本。
