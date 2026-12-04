# 本機用：在後端映像檔上加 SoftHSM2（軟體的 PKCS#11），讓本機簽得出名、變得了地址。只給 deploy/local/ 用，正式環境接 Luna（compose.luna.yaml）。
# 建置：deploy/local/softhsm.sh 會自動建；手動是 docker build --build-arg HSM_VERSION=<標籤> -t localhost/hsm-signing/backend-softhsm:<標籤> deploy/local/softhsm
# 程式碼不變：後端照樣走 Pkcs11HsmClient，只是 custody.hsm.pkcs11.library 指到 libsofthsm2.so。正式的後端映像檔不含軟體 HSM，只有這個本機用的映像檔有。
ARG HSM_IMAGE_PREFIX=localhost/hsm-signing
ARG HSM_VERSION=local
FROM ${HSM_IMAGE_PREFIX}/backend:${HSM_VERSION}
USER root
# softhsm2：PKCS#11 函式庫與 softhsm2-util（建 token）。opensc 的 pkcs11-tool 與 python3-pycryptodome（keccak）給 seed-test-client.sh 建測試客戶的地址
RUN apt-get update \
 && apt-get install -y --no-install-recommends softhsm2 opensc python3 python3-pycryptodome \
 && rm -rf /var/lib/apt/lists/*
# 套件把 /etc/softhsm 與 /var/lib/softhsm 只開給 softhsm 群組，後端以 uid 10001 執行，所以設定檔與 token 改放自己的位置
# token 放在掛進來的資料夾（deploy/local/.state/data/softhsm），重建容器金鑰還在
ENV SOFTHSM2_CONF=/opt/softhsm/softhsm2.conf
RUN mkdir -p /opt/softhsm/tokens \
 && printf '%s\n' 'directories.tokendir = /opt/softhsm/tokens/' 'objectstore.backend = file' 'log.level = ERROR' > /opt/softhsm/softhsm2.conf
COPY address.py /usr/local/lib/softhsm-local/address.py
USER 10001:10001
