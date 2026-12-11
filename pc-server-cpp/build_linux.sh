#!/usr/bin/env bash
set -e
g++ -O2 -std=c++17 -pthread syncora_server.cpp -o Syncora
echo "[OK] Built native ./Syncora binary ($(du -h Syncora | cut -f1))"
