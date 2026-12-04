# 一次性的 migration 容器：部署時用擁有者帳號跑完就結束，服務本身不拿擁有者密碼。
# 建置（context 是 repo 根目錄）：docker build -f deploy/migrate/Dockerfile -t localhost/hsm-signing/migrate:<git commit> .
# Flyway 版本與後端（Spring Boot 4.1.2）帶的 12.4.0 一致
FROM docker.io/flyway/flyway:12.4.0@sha256:5be18367a9b3979a9f37234c371b80da457a448fb9577bd94d4bf24d923fafac
# 與後端的 Flyway locations 相同：common 與 postgresql
COPY backend/src/main/resources/db/migration/common /flyway/sql/common
COPY backend/src/main/resources/db/migration/postgresql /flyway/sql/postgresql
COPY deploy/migrate/migrate.sh /flyway/migrate.sh
USER 10002:10002
ENTRYPOINT ["/bin/sh", "/flyway/migrate.sh"]
