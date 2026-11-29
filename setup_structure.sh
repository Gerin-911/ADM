#!/bin/bash
# Chạy ở thư mục gốc project ADM/

mk() {  # mk <module_path> <package_path> <subdirs...>
  local module=$1; local pkg=$2; shift 2
  for d in "$@"; do
    local dir="$module/src/main/java/$pkg/$d"
    mkdir -p "$dir"
    touch "$dir/.gitkeep"
  done
}

# ---- Feature modules (Clean Architecture đầy đủ) ----
for f in auth matching chat report; do
  mk "feature/$f" "com/adm/feature/$f" \
     ui/components \
     domain/model domain/repository domain/usecase \
     data/repository data/remote data/local data/mapper \
     di
done

# ---- Core modules ----
mk core/crypto   com/adm/core/crypto   keyexchange cipher keystore safety model
mk core/network  com/adm/core/network  websocket rest upload model di
mk core/database com/adm/core/database dao entity di
mk core/ui       com/adm/core/ui       theme components util

# ---- App module ----
mk app com/adm/app navigation di

echo "Xong. Hãy Sync Gradle rồi xem lại bằng chế độ Project."