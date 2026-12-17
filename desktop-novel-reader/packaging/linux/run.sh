#!/usr/bin/env bash
# Novel Reader Linux 启动脚本（自动设置 X11/Wayland 兼容环境并在出错时弹窗提示）
DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
LOG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/novel-reader"
mkdir -p "$LOG_DIR"

export QT_QPA_PLATFORM="${QT_QPA_PLATFORM:-xcb;wayland}"
export LD_LIBRARY_PATH="$DIR/_internal:${LD_LIBRARY_PATH:-}"

chmod +x "$DIR/NovelReader" 2>/dev/null || true
"$DIR/NovelReader" "$@" >>"$LOG_DIR/launcher.log" 2>&1
code=$?

if [ "$code" -ne 0 ]; then
  tail_err="$(tail -n 15 "$LOG_DIR/launcher.log" 2>/dev/null)"
  msg="Novel Reader 启动失败（退出码 $code）\n架构：$(uname -m)\n日志：$LOG_DIR/launcher.log\n\n$tail_err"
  echo -e "$msg" >&2
  if command -v zenity >/dev/null 2>&1; then
    zenity --error --title="Novel Reader 启动失败" --width=520 --text="$msg" 2>/dev/null || true
  elif command -v kdialog >/dev/null 2>&1; then
    kdialog --error "$msg" --title "Novel Reader 启动失败" 2>/dev/null || true
  elif command -v notify-send >/dev/null 2>&1; then
    notify-send "Novel Reader 启动失败" "退出码 $code，详见 $LOG_DIR/launcher.log" 2>/dev/null || true
  fi
fi
exit "$code"
