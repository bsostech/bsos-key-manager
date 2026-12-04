# 排程容器：呼叫紀錄的分割維護、每日系統檢查。跟資料庫同一個基底映像檔（psql 版本一致），不拿容器執行環境的 socket。
FROM docker.io/library/postgres:18@sha256:e3d24f6906d0760bf4da0dae872415391ededefad23fd471c47dc53b0ddf3c42
RUN apt-get update && apt-get install -y --no-install-recommends python3 openssl && rm -rf /var/lib/apt/lists/*
COPY call-log-maintenance health-check every /usr/local/bin/
USER 10003:10003
ENTRYPOINT []
