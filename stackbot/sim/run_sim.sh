#!/bin/sh
# Прогон бота на симуляторе игры (нужна Java 17+).
# Аргументы: [игр] [этажей] [истинная задержка мс] [стартовая задержка бота мс] [допуск perfect] [ускорение за этаж]
cd "$(dirname "$0")/.."
mkdir -p build/sim
javac -encoding UTF-8 -d build/sim app/src/main/java/com/stackbot/core/BotCore.java sim/src/com/stackbot/sim/*.java || exit 1
java -Djava.awt.headless=true -Dstdout.encoding=UTF-8 -cp build/sim com.stackbot.sim.SimRunner "${1:-5}" "${2:-50}" "${3:-40}" "${4:-45}" "${5:-0.03}" "${6:-0.03}"
