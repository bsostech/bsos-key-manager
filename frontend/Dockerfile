# 後台頁面映像檔：只送建置好的靜態檔，不對外開埠，由閘道轉進來。
# 在 repo 根目錄建置：docker build --build-context repo=. -t localhost/hsm-signing/frontend:<git commit> frontend
# （repo 這個具名的建置範圍只用來帶入根目錄的授權檔）
# 建置階段用維運人員的電腦自己的架構跑（$BUILDPLATFORM）：產物是靜態檔，跟 CPU 架構無關
FROM --platform=$BUILDPLATFORM docker.io/library/node:24-alpine@sha256:a34ab6d7f6f4813f4d0c5469d74685604b962fbdbf5793a7bc7b4998ecb867c8 AS build
WORKDIR /src
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY . .
RUN npm run build

FROM docker.io/nginx/nginx-unprivileged:1.30.7-alpine@sha256:0c53a1f2890c3526bfd201440f0fd3970e5b78f80630f58284aad0d34b5ec7bd
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY security-headers.conf /etc/nginx/security-headers.conf
COPY --from=build /src/dist /usr/share/nginx/html
# 授權聲明跟著映像檔一起散布（含打包進產物的字型的授權）；放在網站根目錄之外，不對外提供
COPY --from=repo NOTICE LICENSE /licenses/
COPY --from=repo third_party/NOTICES-frontend.txt /licenses/third_party/
COPY --from=repo third_party/fonts /licenses/third_party/fonts
COPY --from=repo third_party/licenses/shadcn-LICENSE.txt /licenses/third_party/licenses/
EXPOSE 8080
