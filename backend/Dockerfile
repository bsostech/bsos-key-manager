# 後端映像檔。在 repo 根目錄建置：docker build --build-context repo=. -t localhost/hsm-signing/backend:<git commit> backend
# （repo 這個具名的建置範圍只用來帶入根目錄的授權檔）
# 基底映像檔用 digest 釘版本，每月重建時再更新（deploy/README.md）
# 建置階段用維運人員的電腦自己的架構跑（$BUILDPLATFORM）：jar 跟 CPU 架構無關，在 Mac（arm）上用模擬跑 amd64 的 Maven 會失敗
FROM --platform=$BUILDPLATFORM docker.io/library/eclipse-temurin:25-jdk@sha256:83f4a7fc27df94dcc7b8de04d14cbbba8da14406f921e966969c3b09000aa507 AS build
WORKDIR /src
# mvnw 核對的是 Maven zip 檔的 SHA-256（.mvn/wrapper/maven-wrapper.properties）；沒有 unzip 時它會改抓 tar.gz，雜湊對不上就中止
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -q -B dependency:go-offline
COPY src src
RUN ./mvnw -q -B -DskipTests package && cp target/*.jar /app.jar

FROM docker.io/library/eclipse-temurin:25-jre@sha256:ecdc0adb37bde1a281c4d245a3cd535004b1fc8322d560f5b09463b248c81df0
RUN groupadd --system --gid 10001 custody && useradd --system --uid 10001 --gid custody --no-create-home custody
COPY --from=build /app.jar /app/app.jar
# 授權聲明跟著映像檔一起散布
COPY --from=repo NOTICE LICENSE /licenses/
COPY --from=repo third_party/NOTICES-backend.txt /licenses/third_party/
USER 10001:10001
EXPOSE 18080
# -Xmx768m：以 2 GB 記憶體的主機為準，其餘留給資料庫與閘道；主機記憶體較大時可以調高。
# 放在環境變數，用同一個映像檔跑維護模式（command 給 call-log-maintenance）的容器換成較小的值，ENTRYPOINT 的其他參數照用。
ENV JAVA_TOOL_OPTIONS="-Xmx768m"
# --add-modules 與 --add-opens 給 HSM 用（Pkcs11HsmClient 用 JDK 的 PKCS#11 底層介面）；沒接 HSM 時沒有作用。
# -XX:-UseBASE64Intrinsics 暫時避開 CVE-2026-114938（支援 AVX-512 VBMI 的 x86 CPU 上，Base64 解碼會寫超出陣列）；
# Temurin 出修正版、上面兩個映像檔更新後拿掉。
# command 的參數接在後面傳給 main：call-log-maintenance 是呼叫紀錄的分割維護，不啟動服務（見 HsmSigningApplication）。
ENTRYPOINT ["java", "-XX:-UseBASE64Intrinsics", "--add-modules", "jdk.crypto.cryptoki", "--add-opens", "jdk.crypto.cryptoki/sun.security.pkcs11.wrapper=ALL-UNNAMED", "-jar", "/app/app.jar"]
