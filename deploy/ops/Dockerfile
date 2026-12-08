# 排程容器：呼叫紀錄的分割維護。跟資料庫同一個基底映像檔（psql 版本一致），不拿容器執行環境的 socket。
FROM docker.io/library/postgres:18@sha256:e3d24f6906d0760bf4da0dae872415391ededefad23fd471c47dc53b0ddf3c42
RUN apt-get update && apt-get install -y --no-install-recommends python3 && rm -rf /var/lib/apt/lists/*
COPY call-log-maintenance every /usr/local/bin/
USER 10002:10002
ENTRYPOINT []
