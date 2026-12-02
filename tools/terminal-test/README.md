# Проверка терминала без телефона

Воспроизводит проблемы описаний терминала (terminfo) и мыши в консольных утилитах: запускает arm64-бинарник под `qemu-user`
в псевдотерминале, рисует экран эмулятором `pyte`, отправляет клики мыши в обоих форматах (X10 и SGR).

```
apt-get install qemu-user-static ncurses-bin
pip install pyte                       # на Debian/Ubuntu: --break-system-packages
export MCT_DIR=/tmp/mct                # здесь лежат mc и share/mc (распакованный mc-data.tar.gz)
python3 tools/terminal-test/mouse-matrix.py
```

Для проверки обёртки запуска: `harness.CMD = ['/bin/sh', 'путь/к/wrap_mc']` (интерпретатор указывать явно: в песочнице нет `/system/bin/sh`).
Подробнее — `docs/TOOL-LAUNCHERS.md`.
