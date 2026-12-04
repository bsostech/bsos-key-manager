#!/bin/sh
# 擁有者密碼從祕密檔讀，不經環境變數（docker inspect 看得到環境變數）
set -eu
FLYWAY_PASSWORD="$(cat /run/secrets/CUSTODY_OWNER_PASSWORD)"
export FLYWAY_PASSWORD
exec flyway -url="$CUSTODY_DB_URL" -user="$CUSTODY_OWNER_USER" \
  -defaultSchema=custody -locations=filesystem:/flyway/sql \
  -validateMigrationNaming=true -outOfOrder=false migrate
